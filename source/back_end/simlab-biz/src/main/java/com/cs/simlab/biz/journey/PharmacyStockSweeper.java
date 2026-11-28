package com.cs.simlab.biz.journey;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 药房库存水位巡检：按品种把「药房可用量」与安全线比一遍，低于线的自动从药库调拨补齐。
 *
 * <p>为什么单独立这一条：HIS 里的 stock_status 只会在开方锁库、发药扣减时顺手刷一下
 * （可用量归零才变 3-缺货、全被锁定才变 2-预警），没有按品种的安全线概念，
 * 于是「掉到 5 片还没人管」这种状态在系统里根本不存在——预警清单里只剩已经卖空的批次。
 *
 * <p>这里补的是人那一环：每轮把药房在架品种捞出来，低于线就下拨。调拨走真实三步
 * （建单 → 确认发出 → 确认接收），单据、两行流水、两边库存都是 HIS 自己的账，
 * 不是直接改库存数——不然「补货」这件事在留痕里就没有凭证。
 *
 * <p>三条纪律：
 * <ul>
 *   <li>只巡药房已有批次的品种：从来没上架的药走请领/采购，不是水位问题；</li>
 *   <li>同品种补完冷却一段时间，别每轮都刷一张调拨单；</li>
 *   <li>一轮最多补几个品种，避免一次把药库搬空、也避免留痕里刷屏。</li>
 * </ul>
 */
public final class PharmacyStockSweeper {

    private static final Logger log = LoggerFactory.getLogger(PharmacyStockSweeper.class);

    private static final int ROOM_WAREHOUSE = 1;
    private static final int ROOM_PHARMACY = 2;
    /** HIS 分页上限就是 200，传再大也会被夹回来。 */
    private static final int PAGE_SIZE = 200;
    private static final int MAX_PAGES = 30;

    private final BizSimProperties props;
    private final JsonHttp http;
    private final RolePool pool;

    /** drugId → 上次补货时间戳，用于冷却。 */
    private final Map<Long, Long> lastRestockAt = new HashMap<>();

    public PharmacyStockSweeper(BizSimProperties props, JsonHttp http, RolePool pool) {
        this.props = props;
        this.http = http;
        this.pool = pool;
    }

    /** 单个品种的处置结果，直接拿来写留痕环节。 */
    public record Action(String drugName, double before, int line, int request, String result, boolean ok) {
    }

    /** 一轮巡检的汇总。{@code skipped} 非空表示这一轮没巡检（缺岗位/药房没批次）。 */
    public record Report(int scanned, int belowLine, String skipped, List<Action> actions) {
        public boolean moved() {
            return !actions.isEmpty();
        }
    }

    private record Batch(long id, String batchNo, double available, LocalDate expiry) {
    }

    private record Need(long drugId, String name, double available, int line) {
    }

    /** 一个库位下某品种的在架批次；available 只算未过期批次（过期批次的可用量 HIS 也算，但锁库不认）。 */
    private static final class Stat {
        final long drugId;
        final String name;
        final List<Batch> valid = new ArrayList<>();

        Stat(long drugId, String name) {
            this.drugId = drugId;
            this.name = name;
        }

        double available() {
            double sum = 0;
            for (Batch b : valid) {
                sum += b.available;
            }
            return sum;
        }
    }

    public synchronized Report sweep() {
        RoleSession pharmacist = pool.one("pharmacist");
        if (pharmacist == null) {
            return new Report(0, 0, "缺药剂师岗位（pharmacist）", List.of());
        }
        BizSimProperties.Journey cfg = props.getJourney();
        Map<Long, Stat> pharmacy = loadRoom(pharmacist, ROOM_PHARMACY);
        if (pharmacy.isEmpty()) {
            return new Report(0, 0, "药房没有在架批次", List.of());
        }

        int defaultLine = Math.max(1, cfg.getStockSafeLine());
        Map<String, Integer> lines = cfg.getStockWatchLines() == null ? Map.of() : cfg.getStockWatchLines();

        List<Need> below = new ArrayList<>();
        for (Stat s : pharmacy.values()) {
            int line = lines.getOrDefault(s.name, defaultLine);
            if (s.available() < line) {
                below.add(new Need(s.drugId, s.name, s.available(), line));
            }
        }
        // 越接近断货的越先补：按「剩余占安全线的比例」排，快没了的排前面
        below.sort(Comparator.comparingDouble(n -> n.available / Math.max(1, n.line)));
        int scanned = pharmacy.size();
        if (below.isEmpty()) {
            log.debug("库存水位巡检：药房 {} 个品种均在安全线上", scanned);
            return new Report(scanned, 0, null, List.of());
        }

        Map<Long, Stat> warehouse = loadRoom(pharmacist, ROOM_WAREHOUSE);
        long now = System.currentTimeMillis();
        long cooldownMs = Math.max(1, cfg.getStockWatchCooldownMinutes()) * 60_000L;
        int budget = Math.max(1, cfg.getStockWatchMaxPerSweep());
        List<Action> actions = new ArrayList<>();

        for (Need need : below) {
            if (actions.size() >= budget) {
                break;
            }
            Long last = lastRestockAt.get(need.drugId);
            if (last != null && now - last < cooldownMs) {
                continue;
            }
            Action action = restock(pharmacist, need, warehouse, cfg);
            actions.add(action);
            if (action.ok()) {
                lastRestockAt.put(need.drugId, System.currentTimeMillis());
            }
        }

        log.info("库存水位巡检：药房 {} 个品种，{} 个低于安全线，本轮处置 {} 个",
                scanned, below.size(), actions.size());
        return new Report(scanned, below.size(), null, actions);
    }

    /** 单个品种：药库够就直接调拨，不够先给药库补一批再调拨，最后回读药房可用量核对。 */
    private Action restock(RoleSession pharmacist, Need need, Map<Long, Stat> warehouse,
                           BizSimProperties.Journey cfg) {
        int target = Math.max(need.line + 1, need.line * Math.max(2, cfg.getStockTargetFactor()));
        int want = Math.max(1, (int) Math.ceil(target - need.available));

        Stat wh = warehouse.get(need.drugId);
        double whAvailable = wh == null ? 0 : wh.available();
        if (whAvailable < want) {
            // 药库也不够：给「药库已有的未过期批次」加量（stockInbound，药剂师有 stock:edit）。
            // 不用 stockUpsert 建新批：HIS 手工建批接口目前稳定 500（原因见 README 门诊章节），
            // 而且真进货本来就该走采购入库，仿真不替采购做主。
            if (wh == null || wh.valid.isEmpty()) {
                return new Action(need.name, need.available, need.line, want,
                        "药库没有该品种批次，需走采购入库后再下拨", false);
            }
            int refill = want + need.line;
            Batch oldest = wh.valid.get(0);
            CallResult inbound = http.post("/pharmacy/stockInbound", pharmacist.token(),
                    http.mapper().createObjectNode()
                            .put("stockId", oldest.id())
                            .put("quantity", refill).toString());
            if (inbound.bizCode() != 200) {
                return new Action(need.name, need.available, need.line, want,
                        "药库加量失败：" + inbound.message(), false);
            }
            wh = loadDrug(pharmacist, ROOM_WAREHOUSE, need.drugId, need.name);
            warehouse.put(need.drugId, wh);
            if (wh == null || wh.available() <= 0) {
                return new Action(need.name, need.available, need.line, want, "药库加量后仍无可用批次", false);
            }
        }

        ArrayNode items = http.mapper().createArrayNode();
        int remain = want;
        // FEFO：效期近的先下拨，药房里不该越积越多临期货
        List<Batch> batches = new ArrayList<>(wh.valid);
        batches.sort(Comparator.comparing(b -> b.expiry));
        for (Batch b : batches) {
            if (remain <= 0) {
                break;
            }
            int take = (int) Math.min(Math.floor(b.available), remain);
            if (take <= 0) {
                continue;
            }
            ObjectNode row = items.addObject();
            row.put("stockId", b.id);
            row.put("applyQuantity", take);
            remain -= take;
        }
        if (remain > 0) {
            return new Action(need.name, need.available, need.line, want,
                    "药库可用批次凑不齐 " + want + "，还差 " + remain, false);
        }

        ObjectNode body = http.mapper().createObjectNode();
        body.put("transferType", 1);
        body.put("reason", "库存水位巡检：药房可用 " + fmt(need.available) + " 低于安全线 " + need.line);
        body.set("items", items);

        Call created = postWithFallback(issuer(pharmacist), "/pharmacy/drugTransfer/upsert", body.toString());
        if (created.result().bizCode() != 200) {
            return new Action(need.name, need.available, need.line, want,
                    created.hint() + "建调拨单失败：" + created.result().message(), false);
        }
        long transferId = created.result().data().path("id").asLong(0);
        if (transferId <= 0) {
            return new Action(need.name, need.available, need.line, want,
                    created.hint() + "建单成功但没拿到调拨单号", false);
        }
        CallResult out = http.post("/pharmacy/drugTransfer/confirmOut", pharmacist.token(),
                http.mapper().createObjectNode().put("id", transferId).toString());
        if (out.bizCode() != 200) {
            return new Action(need.name, need.available, need.line, want,
                    created.hint() + "确认发出失败（单 " + transferId + "）：" + out.message(), false);
        }
        CallResult in = http.post("/pharmacy/drugTransfer/confirmIn", pharmacist.token(),
                http.mapper().createObjectNode().put("id", transferId).toString());
        if (in.bizCode() != 200) {
            // 发出已扣药库，单子停在「待接收」，这里必须写明白，否则账面会像凭空少了货
            return new Action(need.name, need.available, need.line, want,
                    created.hint() + "确认接收失败（单 " + transferId + "，药库已扣、单据停在待接收）：" + in.message(), false);
        }

        // 账不是看返回值就算平的：回读药房可用量，确认真的补上去了
        Stat after = loadDrug(pharmacist, ROOM_PHARMACY, need.drugId, need.name);
        double nowAvailable = after == null ? 0 : after.available();
        boolean raised = nowAvailable > need.available;
        return new Action(need.name, need.available, need.line, want,
                created.hint() + "调拨单 " + transferId + " 已收：" + fmt(need.available) + " → " + fmt(nowAvailable), raised);
    }

    /**
     * 建单走「药库管理员」：HIS 里 pharmacy:drugTransfer:add 只给了这个角色，
     * 药剂师手上只有发出/接收（drugTransfer:edit）。没有该岗位时退回药剂师，失败了再降级管理员。
     */
    private RoleSession issuer(RoleSession pharmacist) {
        RoleSession warehouse = pool.one("warehouse");
        return warehouse != null ? warehouse : pharmacist;
    }

    /**
     * HIS 里建调拨单的 authority 只给了「药库管理员」，药剂师只有发出/接收（edit）。
     * 仿真没有药库管理员账号时，建单会 403——这里降级用管理员代建，并在留痕里写明白，
     * 免得自动补货悄悄停摆、还让人以为是没巡检到。
     */
    private record Call(CallResult result, boolean viaAdmin) {
        String hint() {
            return viaAdmin ? "【药剂师无建单权限（pharmacy:drugTransfer:add），管理员代建】" : "";
        }
    }

    private Call postWithFallback(RoleSession user, String path, String body) {
        CallResult direct = http.post(path, user.token(), body);
        if (direct.bizCode() != 403) {
            return new Call(direct, false);
        }
        RoleSession admin = pool.one("admin");
        if (admin == null) {
            return new Call(direct, false);
        }
        log.warn("药剂师建单被拒（{}），改用管理员代建 {}", path, direct.message());
        return new Call(http.post(path, admin.token(), body), true);
    }

    /** 整库位扫一遍：药库和药房都按「品种 → 未过期批次」收成一张表。 */
    private Map<Long, Stat> loadRoom(RoleSession pharmacist, int room) {
        Map<Long, Stat> byDrug = new LinkedHashMap<>();
        for (int page = 1; page <= MAX_PAGES; page++) {
            ObjectNode q = http.mapper().createObjectNode();
            q.put("stockRoom", room);
            q.put("pageNum", page);
            q.put("pageSize", PAGE_SIZE);
            CallResult r = http.post("/pharmacy/stockListPage", pharmacist.token(), q.toString());
            if (r.bizCode() != 200) {
                log.warn("取{}库存失败：{} {}", room == ROOM_WAREHOUSE ? "药库" : "药房", r.bizCode(), r.message());
                break;
            }
            JsonNode records = r.data().path("records");
            if (!records.isArray() || records.size() == 0) {
                break;
            }
            for (JsonNode n : records) {
                collect(byDrug, n);
            }
            long total = r.data().path("total").asLong(records.size());
            if ((long) page * PAGE_SIZE >= total) {
                break;
            }
        }
        return byDrug;
    }

    /** 单个品种的库位快照（补药库之后用它重取，不必再扫整库）。 */
    private Stat loadDrug(RoleSession pharmacist, int room, long drugId, String drugName) {
        ObjectNode q = http.mapper().createObjectNode();
        q.put("drugName", drugName);
        q.put("stockRoom", room);
        q.put("pageNum", 1);
        q.put("pageSize", PAGE_SIZE);
        CallResult r = http.post("/pharmacy/stockListPage", pharmacist.token(), q.toString());
        if (r.bizCode() != 200) {
            return null;
        }
        Map<Long, Stat> one = new LinkedHashMap<>();
        for (JsonNode n : r.data().path("records")) {
            collect(one, n);
        }
        return one.get(drugId);
    }

    private void collect(Map<Long, Stat> byDrug, JsonNode n) {
        long drugId = n.path("drugId").asLong(0);
        if (drugId <= 0) {
            return;
        }
        String name = n.path("drugName").asText("");
        Stat stat = byDrug.computeIfAbsent(drugId, k -> new Stat(k, name));
        double available = n.path("availableQuantity").asDouble(0);
        String expiry = n.path("expiryDate").asText("");
        LocalDate exp = expiry.isBlank() ? null : LocalDate.parse(expiry.substring(0, 10));
        // 过期批次照旧留在库里（等人报损），但不算水位、不参与下拨——FEFO 也轮不到它们
        if (exp != null && exp.isBefore(LocalDate.now())) {
            return;
        }
        if (available <= 0) {
            return;
        }
        long id = n.path("id").asLong(0);
        if (id <= 0) {
            return;
        }
        stat.valid.add(new Batch(id, n.path("batchNo").asText(""), available, exp == null ? LocalDate.MAX : exp));
    }

    private static String fmt(double v) {
        return v == Math.floor(v) ? String.valueOf((long) v) : String.format("%.1f", v);
    }
}
