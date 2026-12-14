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
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 采购需求巡检：每天把在库水位、近期消耗、批次效期和设备状态过一遍，只有真缺才下单。
 *
 * <p>为什么要有这一条：HIS 的采购单是「人点出来的」，仿真里如果按张数随机造单，
 * 就会出现药库堆满还在进货、断货的品种反而没人管的怪现象。真实医院的采购是三条事实驱动：
 * <ul>
 *   <li>药品：全院可用量撑不到补货周期（按近 N 天发药速度折算），或远期批次不足（临期批次一过就断档）；</li>
 *   <li>耗材：在库量低于安全线，或有效批次快到期、到期后接不上；</li>
 *   <li>设备：报废需要补置，停用且维保/计量长期失效的该评估更换。</li>
 * </ul>
 *
 * <p>下单、审批、到货入库全部走 HIS 真实接口，单据与库存都由 HIS 自己落账：
 * 本轮建的采购单当日审批，次日巡检时做「到货入库」（采购 → 审批 → 入库三段都在留痕里）。
 *
 * <p>三条纪律：
 * <ul>
 *   <li>在途量算进可用量：已经下过单还没到货的，不重复买；</li>
 *   <li>不动销且已清零的品种不买（那是停采，不是缺货）；</li>
 *   <li>同品种下单/建批后冷却一段时间，避免每天刷同一张单。</li>
 * </ul>
 */
public final class ProcurementSweeper {

    private static final Logger log = LoggerFactory.getLogger(ProcurementSweeper.class);

    private static final int ROOM_WAREHOUSE = 1;
    private static final int ROOM_PHARMACY = 2;
    /** HIS 分页上限 200，写大了也会被夹回来。 */
    private static final int PAGE_SIZE = 200;
    private static final int MAX_PAGES = 30;
    /** 30 天内到期的批次不算「远期可用」：这段时间里到货也来不及消化。 */
    private static final int NEAR_EXPIRY_DAYS = 30;
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");

    private final BizSimProperties props;
    private final JsonHttp http;
    private final RolePool pool;

    /** 上次实际动作时间（DRUG:12 / CONSUMABLE:35 / EQUIPMENT:88），给重复触发降温。 */
    private final Map<String, Long> lastActionAt = new HashMap<>();

    public ProcurementSweeper(BizSimProperties props, JsonHttp http, RolePool pool) {
        this.props = props;
        this.http = http;
        this.pool = pool;
    }

    /** 一条动作：建采购单、到货入库、建耗材批次、设备采购建议。 */
    public record Action(String kind, String subject, String detail, boolean ok) {
    }

    /** 一轮巡检的汇总。{@code skipped} 非空表示这一轮没跑（缺关键岗位）。 */
    public record Report(int drugScanned, int consumableScanned, int equipmentScanned,
                         int inTransitReceived, List<Action> actions, String skipped) {
        public boolean moved() {
            return !actions.isEmpty();
        }

        public long placed() {
            return actions.stream().filter(a -> "DRUG".equals(a.kind()) || "CONSUMABLE".equals(a.kind())).count();
        }

        public long failed() {
            return actions.stream().filter(a -> !a.ok()).count();
        }
    }

    private record Drug(long id, String name, String unit, double retail) {
    }

    private record DrugStock(String name, double total, double effective, double nearExpiry) {
    }

    private record ConItem(long id, String code, String name, String unit, double retail) {
    }

    private record ConStock(double total, double effective, String supplier, String location, double costPrice) {
    }

    private record Supplier(long id, String name) {
    }

    private record InboundRef(long id, int status) {
    }

    private record DrugNeed(Drug drug, double available, double daily, double inTransit, int quantity,
                            String reason, Supplier supplier) {
    }

    public synchronized Report sweep() {
        RoleSession reader = pool.one("pharmacist");
        RoleSession buyer = pool.one("warehouse");
        if (reader == null && buyer == null) {
            return new Report(0, 0, 0, 0, List.of(), "缺药剂师与药库管理员岗位，采购巡检无法取数");
        }
        RoleSession read = reader != null ? reader : buyer;
        RoleSession purchase = buyer != null ? buyer : reader;
        List<Action> actions = new ArrayList<>();

        int received = receiveArrivals(purchase, actions);
        int drugScanned = scanDrugs(read, purchase, actions);
        int conScanned = scanConsumables(actions);
        int eqScanned = scanEquipment(actions);

        log.info("采购需求巡检：药品 {} 个品种、耗材 {} 个品种、设备 {} 台，动作 {} 条（到货入库 {} 张）",
                drugScanned, conScanned, eqScanned, actions.size(), received);
        return new Report(drugScanned, conScanned, eqScanned, received, actions, null);
    }

    // ─────────────────────────── 到货入库 ───────────────────────────

    /**
     * 已审批但还没入库的采购单：下单当天算在途，隔天当到货处理（入库单审核 → 入库）。
     * 一张单可能停在「入库单已生成未审核」，这里按入库单状态续跑，不重复生成。
     */
    private int receiveArrivals(RoleSession buyer, List<Action> actions) {
        if (!props.getJourney().isProcurementReceive()) {
            return 0;
        }
        int budget = Math.max(1, props.getJourney().getProcurementMaxOrders());
        LocalDate today = LocalDate.now();

        ObjectNode q = http.mapper().createObjectNode();
        q.put("pageNum", 1);
        q.put("pageSize", 100);
        q.put("approvalStatus", 1);
        CallResult r = http.post("/purchase/listPage", buyer.token(), q.toString());
        if (r.bizCode() != 200) {
            log.warn("采购巡检取在途采购单失败：{} {}", r.bizCode(), r.message());
            return 0;
        }
        int done = 0;
        for (JsonNode n : r.data().path("records")) {
            if (done >= budget) {
                break;
            }
            long orderId = n.path("orderId").asLong(0);
            String orderNo = n.path("orderNo").asText("");
            if (orderId <= 0 || n.path("inboundDone").asBoolean(false)) {
                continue;
            }
            LocalDate ordered = date(n.path("orderTime").asText(""));
            // 当天审批当天下单，货不可能当天到：至少隔一天再入库
            if (ordered == null || !ordered.isBefore(today)) {
                continue;
            }
            InboundRef ref = findInbound(buyer, orderNo);
            if (ref == null) {
                ObjectNode body = http.mapper().createObjectNode().put("orderId", orderId);
                CallResult created = http.post("/purchase/generateInbound", buyer.token(), body.toString());
                if (created.bizCode() != 200) {
                    actions.add(new Action("RECEIVE", "采购单 " + orderNo,
                            "生成入库单失败：" + created.message(), false));
                    continue;
                }
                ref = new InboundRef(created.data().path("id").asLong(0), 1);
            }
            if (ref.id() <= 0) {
                actions.add(new Action("RECEIVE", "采购单 " + orderNo, "没拿到入库单号", false));
                continue;
            }
            if (ref.status() == 1) {
                CallResult audited = http.post("/drugInbound/audit", buyer.token(),
                        http.mapper().createObjectNode().put("inboundId", ref.id()).toString());
                if (audited.bizCode() != 200) {
                    actions.add(new Action("RECEIVE", "入库单 " + ref.id(),
                            "审核失败：" + audited.message(), false));
                    continue;
                }
            }
            CallResult stocked = http.post("/drugInbound/stockIn", buyer.token(),
                    http.mapper().createObjectNode().put("inboundId", ref.id()).toString());
            if (stocked.bizCode() != 200) {
                actions.add(new Action("RECEIVE", "入库单 " + ref.id(),
                        "入库失败：" + stocked.message(), false));
                continue;
            }
            done++;
            actions.add(new Action("RECEIVE", "采购单 " + orderNo,
                    "到货验收完成，入库单 " + ref.id() + " 已入库，批次与流水由 HIS 落账", true));
        }
        return done;
    }

    /** 按来源采购单号找未取消的入库单（1-待审核 2-已审核 3-已入库）。 */
    private InboundRef findInbound(RoleSession buyer, String orderNo) {
        if (orderNo.isBlank()) {
            return null;
        }
        ObjectNode q = http.mapper().createObjectNode();
        q.put("pageNum", 1);
        q.put("pageSize", 10);
        q.put("purchaseOrderNo", orderNo);
        CallResult r = http.post("/drugInbound/listPage", buyer.token(), q.toString());
        if (r.bizCode() != 200) {
            return null;
        }
        for (JsonNode n : r.data().path("records")) {
            int status = n.path("inboundStatus").asInt(0);
            if (status >= 1 && status <= 3) {
                return new InboundRef(n.path("id").asLong(0), status);
            }
        }
        return null;
    }

    // ─────────────────────────── 药品 ───────────────────────────

    private int scanDrugs(RoleSession reader, RoleSession buyer, List<Action> actions) {
        List<Drug> drugs = loadDrugs(reader);
        if (drugs.isEmpty()) {
            log.warn("采购巡检读不到药品字典，跳过药品采购");
            return 0;
        }
        Map<Long, DrugStock> warehouse = loadRoom(reader, ROOM_WAREHOUSE);
        Map<Long, DrugStock> pharmacy = loadRoom(reader, ROOM_PHARMACY);
        Map<Long, Double> usage = loadDrugUsage(reader);
        Map<Long, Double> inTransit = loadInTransit(buyer);

        BizSimProperties.Journey cfg = props.getJourney();
        double coverDays = Math.max(1, cfg.getProcurementCoverDays());
        int safeLine = Math.max(1, cfg.getProcurementDrugSafeLine());

        List<DrugNeed> needs = new ArrayList<>();
        for (Drug d : drugs) {
            DrugStock w = warehouse.get(d.id());
            DrugStock p = pharmacy.get(d.id());
            double available = (w == null ? 0 : w.total()) + (p == null ? 0 : p.total());
            double effective = (w == null ? 0 : w.effective()) + (p == null ? 0 : p.effective());
            double daily = usage.getOrDefault(d.id(), 0.0);
            double transit = inTransit.getOrDefault(d.id(), 0.0);
            // 不动销的品种没有「缺」这回事：这几天没人开方，就不替它备货
            if (daily <= 0) {
                continue;
            }
            double triggerLine = daily * coverDays;
            boolean lowWater = available + transit < triggerLine;
            // 远期批次（30 天内不会过期的部分）撑不到覆盖线：临期批次一过就断档，得提前补
            boolean nearExpiryGap = effective + transit < triggerLine;
            if (!lowWater && !nearExpiryGap) {
                continue;
            }
            // 补到「覆盖天数 + 一周周转」，低储量兜底；算量时用可用量与远期量的较小值
            double target = Math.max(daily * (coverDays + 7), safeLine);
            double usable = Math.min(available, effective);
            int quantity = (int) Math.ceil(target - usable - transit);
            // 单品种一次最多备到 30 天用量（且不低于安全线 3 倍）：异常消耗不该变成天量订单
            int cap = (int) Math.ceil(Math.max(daily * 30, safeLine * 3d));
            quantity = Math.min(quantity, Math.max(safeLine, cap));
            if (quantity < 1) {
                quantity = 1;
            }
            String reason = describeDrug(available, effective, daily, coverDays, transit, target);
            needs.add(new DrugNeed(d, available, daily, transit, quantity, reason, null));
        }
        if (needs.isEmpty()) {
            return drugs.size();
        }
        // 越接近断货越先买：按可用天数升序
        needs.sort(Comparator.comparingDouble(n -> n.daily() > 0 ? n.available() / n.daily() : Double.MAX_VALUE));

        List<Supplier> suppliers = loadSuppliers(buyer, 1);
        if (suppliers.isEmpty()) {
            actions.add(new Action("DRUG", "药品采购", "没有启用的药品供应商，无法下单", false));
            return drugs.size();
        }

        // 按品种主数据的配送关系分给供应商（id 取模，稳定不跳），再按供应商成单
        Map<Long, List<DrugNeed>> bySupplier = new LinkedHashMap<>();
        int lines = 0;
        int maxLines = Math.max(1, props.getJourney().getProcurementMaxLines());
        for (DrugNeed n : needs) {
            if (lines >= maxLines) {
                break;
            }
            Supplier s = suppliers.get((int) (n.drug().id() % suppliers.size()));
            bySupplier.computeIfAbsent(s.id(), k -> new ArrayList<>()).add(n);
            lines++;
        }
        int orders = 0;
        for (Map.Entry<Long, List<DrugNeed>> e : bySupplier.entrySet()) {
            if (orders >= Math.max(1, props.getJourney().getProcurementMaxOrders())) {
                break;
            }
            Supplier s = suppliers.stream().filter(x -> x.id() == e.getKey()).findFirst().orElse(null);
            if (s == null) {
                continue;
            }
            Action a = placeDrugOrder(buyer, s, e.getValue());
            actions.add(a);
            orders++;
        }
        return drugs.size();
    }

    private String describeDrug(double available, double effective, double daily,
                                double coverDays, double inTransit, double target) {
        StringBuilder sb = new StringBuilder();
        if (available <= 0) {
            sb.append("全院可用 0，已断货");
        } else {
            sb.append(String.format("全院可用 %s，日均发药 %.1f，够 %.1f 天（覆盖线 %.0f 天）",
                    fmt(available), daily, available / daily, coverDays));
        }
        if (inTransit > 0) {
            sb.append(String.format("；在途 %s 已计入", fmt(inTransit)));
        }
        if (effective + 0.001 < available) {
            sb.append(String.format("；其中 %s 在 %d 天内到期，远期可用只有 %s",
                    fmt(available - effective), NEAR_EXPIRY_DAYS, fmt(effective)));
        }
        sb.append(String.format("；补到 %s（覆盖 %.0f 天 + 一周周转）", fmt(target), coverDays));
        return sb.toString();
    }

    private Action placeDrugOrder(RoleSession buyer, Supplier supplier, List<DrugNeed> lines) {
        BizSimProperties.Journey cfg = props.getJourney();
        long now = System.currentTimeMillis();
        long cooldownMs = Math.max(1, cfg.getProcurementCooldownHours()) * 3600_000L;

        List<DrugNeed> fresh = new ArrayList<>();
        for (DrugNeed n : lines) {
            Long last = lastActionAt.get("DRUG:" + n.drug().id());
            if (last != null && now - last < cooldownMs) {
                continue;
            }
            fresh.add(n);
        }
        if (fresh.isEmpty()) {
            return new Action("DRUG", supplier.name(), "触发品种都在冷却期内，本轮不动", true);
        }

        ArrayNode items = http.mapper().createArrayNode();
        LocalDate today = LocalDate.now();
        for (DrugNeed n : fresh) {
            ObjectNode row = items.addObject();
            row.put("drugId", n.drug().id());
            row.put("quantity", n.quantity());
            row.put("unitPrice", unitPrice(n.drug()));
            row.put("batchNo", batchNo("CG", n.drug().id()));
            row.put("productionDate", today.toString());
            row.put("expiryDate", today.plusMonths(24).toString());
            row.put("remark", n.reason());
        }
        ObjectNode body = http.mapper().createObjectNode();
        body.put("supplierId", supplier.id());
        body.put("orderTime", LocalDateTime.now().toString());
        // 审批接口会拿审批意见覆盖订单备注，所以两边写同一句，别让「为什么买」被冲掉
        String summary = String.format("采购需求巡检：%d 个品种低于覆盖线（%s）",
                fresh.size(), summarize(fresh));
        body.put("remark", summary);
        body.set("items", items);

        CallResult created = http.post("/purchase/upsert", buyer.token(), body.toString());
        if (created.bizCode() != 200) {
            return new Action("DRUG", supplier.name(), "建采购单失败：" + created.message(), false);
        }
        long orderId = created.data().path("orderId").asLong(0);
        String orderNo = created.data().path("orderNo").asText("");
        // 库房主任当日审批：不批就永远补不上货，这一环也得有人做
        CallResult audited = http.post("/purchase/audit", buyer.token(),
                http.mapper().createObjectNode()
                        .put("orderId", orderId)
                        .put("approvalStatus", 1)
                        .put("remark", summary + "；库房当日审批").toString());
        for (DrugNeed n : fresh) {
            lastActionAt.put("DRUG:" + n.drug().id(), now);
        }
        if (audited.bizCode() != 200) {
            return new Action("DRUG", orderNo, "采购单已建（" + fresh.size() + " 个品种），审批失败：" + audited.message(), false);
        }
        return new Action("DRUG", orderNo,
                "已下单并审批：" + describeLines(fresh), true);
    }

    private static String summarize(List<DrugNeed> needs) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(3, needs.size()); i++) {
            if (i > 0) {
                sb.append("、");
            }
            sb.append(needs.get(i).drug().name());
        }
        if (needs.size() > 3) {
            sb.append(" 等");
        }
        return sb.toString();
    }

    private static String describeLines(List<DrugNeed> needs) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(5, needs.size()); i++) {
            DrugNeed n = needs.get(i);
            if (i > 0) {
                sb.append("；");
            }
            sb.append(n.drug().name()).append(" × ").append(n.quantity())
                    .append(n.drug().unit() == null ? "" : n.drug().unit());
        }
        if (needs.size() > 5) {
            sb.append(" 等 ").append(needs.size()).append(" 个品种");
        }
        return sb.toString();
    }

    /** 采购价按零售价的固定折扣算，同一品种每次一致，别让单价来回跳。 */
    private static double unitPrice(Drug d) {
        double factor = 0.58 + (d.id() % 20) / 100.0;
        return Math.max(0.01, Math.round(d.retail() * factor * 100) / 100.0);
    }

    private static String batchNo(String prefix, long id) {
        return prefix + LocalDateTime.now().format(STAMP) + "-" + (id % 1000);
    }

    private List<Drug> loadDrugs(RoleSession reader) {
        List<Drug> out = new ArrayList<>();
        // 西药与中成药走采购；中药饮片按 kg 计量、走饮片库，口径不同，这里不掺进来
        for (int type : new int[]{1, 2}) {
            CallResult r = http.get("/system/drug/selectList?drugType=" + type, reader.token());
            if (r.bizCode() != 200 || r.data() == null || !r.data().isArray()) {
                log.warn("取药品字典失败（type={}）：{} {}", type, r.bizCode(), r.message());
                continue;
            }
            for (JsonNode n : r.data()) {
                double retail = n.path("retailPrice").asDouble(0);
                long id = n.path("id").asLong(0);
                if (id <= 0 || retail <= 0) {
                    continue;
                }
                out.add(new Drug(id, n.path("drugName").asText(""), n.path("unit").asText(""), retail));
            }
        }
        return out;
    }

    /** 整库位收成「品种 → 总量 / 远期可用 / 临期量」。 */
    private Map<Long, DrugStock> loadRoom(RoleSession reader, int room) {
        Map<Long, double[]> sums = new LinkedHashMap<>();
        Map<Long, String> names = new HashMap<>();
        LocalDate horizon = LocalDate.now().plusDays(NEAR_EXPIRY_DAYS);
        for (int page = 1; page <= MAX_PAGES; page++) {
            ObjectNode q = http.mapper().createObjectNode();
            q.put("stockRoom", room);
            q.put("pageNum", page);
            q.put("pageSize", PAGE_SIZE);
            CallResult r = http.post("/pharmacy/stockListPage", reader.token(), q.toString());
            if (r.bizCode() != 200) {
                log.warn("取{}库存失败：{} {}", room == ROOM_WAREHOUSE ? "药库" : "药房", r.bizCode(), r.message());
                break;
            }
            JsonNode records = r.data().path("records");
            if (!records.isArray() || records.size() == 0) {
                break;
            }
            for (JsonNode n : records) {
                long drugId = n.path("drugId").asLong(0);
                if (drugId <= 0) {
                    continue;
                }
                LocalDate exp = date(n.path("expiryDate").asText(""));
                // 锁定量盖过库存时 availableQuantity 会是负数，按 0 算，别把水位拉低
                double available = Math.max(0, n.path("availableQuantity").asDouble(0));
                // 已过期批次留在库里等人报损，不算水位
                if (exp != null && exp.isBefore(LocalDate.now())) {
                    continue;
                }
                double[] s = sums.computeIfAbsent(drugId, k -> new double[3]);
                s[0] += available;
                if (exp == null || !exp.isBefore(horizon)) {
                    s[1] += available;
                } else {
                    s[2] += available;
                }
                names.putIfAbsent(drugId, n.path("drugName").asText(""));
            }
            long total = r.data().path("total").asLong(records.size());
            if ((long) page * PAGE_SIZE >= total) {
                break;
            }
        }
        Map<Long, DrugStock> out = new LinkedHashMap<>();
        for (Map.Entry<Long, double[]> e : sums.entrySet()) {
            double[] s = e.getValue();
            out.put(e.getKey(), new DrugStock(names.getOrDefault(e.getKey(), ""), s[0], s[1], s[2]));
        }
        return out;
    }

    /**
     * 近 N 天实发药量折算日均。
     * <p>取发药记录而不是库存流水：药房出库流水只在调拨/报损时写，真正发到患者手上的
     * 减量记在发药记录里，看流水会得出「全院几乎零消耗」的错结论。
     * 发药记录按发药时间倒序，翻到窗口外就停。
     */
    private Map<Long, Double> loadDrugUsage(RoleSession reader) {
        int days = Math.max(1, props.getJourney().getProcurementUsageDays());
        LocalDateTime cutoff = LocalDateTime.now().minusDays(days);
        Map<Long, Double> sums = new HashMap<>();
        for (int page = 1; page <= MAX_PAGES; page++) {
            ObjectNode q = http.mapper().createObjectNode();
            q.put("pageNum", page);
            q.put("pageSize", PAGE_SIZE);
            q.put("dispensingStatus", 2);
            CallResult r = http.post("/charge/dispensing/listPage", reader.token(), q.toString());
            if (r.bizCode() != 200) {
                log.warn("取发药记录失败：{} {}", r.bizCode(), r.message());
                break;
            }
            JsonNode records = r.data().path("records");
            if (!records.isArray() || records.size() == 0) {
                break;
            }
            boolean reachedCutoff = false;
            for (JsonNode n : records) {
                LocalDateTime at = time(n.path("dispensingTime").asText(""));
                if (at == null || at.isBefore(cutoff)) {
                    reachedCutoff = true;
                    continue;
                }
                if (n.path("dispensingStatus").asInt(0) != 2) {
                    continue;
                }
                long drugId = n.path("drugId").asLong(0);
                if (drugId > 0) {
                    sums.merge(drugId, Math.abs(n.path("quantity").asDouble(0)), Double::sum);
                }
            }
            if (reachedCutoff) {
                break;
            }
            long total = r.data().path("total").asLong(records.size());
            if ((long) page * PAGE_SIZE >= total) {
                break;
            }
        }
        Map<Long, Double> daily = new HashMap<>();
        for (Map.Entry<Long, Double> e : sums.entrySet()) {
            daily.put(e.getKey(), e.getValue() / days);
        }
        return daily;
    }

    /** 在途量：已下单未驳回、还没入库的采购明细。 */
    private Map<Long, Double> loadInTransit(RoleSession buyer) {
        Map<Long, Double> out = new HashMap<>();
        LocalDate oldest = LocalDate.now().minusDays(30);
        for (int status = 0; status <= 1; status++) {
            ObjectNode q = http.mapper().createObjectNode();
            q.put("pageNum", 1);
            q.put("pageSize", 30);
            q.put("approvalStatus", status);
            CallResult r = http.post("/purchase/listPage", buyer.token(), q.toString());
            if (r.bizCode() != 200) {
                continue;
            }
            for (JsonNode n : r.data().path("records")) {
                if (n.path("inboundDone").asBoolean(false)) {
                    continue;
                }
                // 挂了很久还没到货的单说明供应商没排上，不该一直压在「在途」里挡着再次采购
                LocalDate ordered = date(n.path("orderTime").asText(""));
                if (ordered != null && ordered.isBefore(oldest)) {
                    continue;
                }
                long orderId = n.path("orderId").asLong(0);
                if (orderId <= 0) {
                    continue;
                }
                CallResult detail = http.get("/purchase/getDetailById?orderId=" + orderId, buyer.token());
                if (detail.bizCode() != 200) {
                    continue;
                }
                for (JsonNode item : detail.data().path("items")) {
                    long drugId = item.path("drugId").asLong(0);
                    if (drugId > 0) {
                        out.merge(drugId, item.path("quantity").asDouble(0), Double::sum);
                    }
                }
            }
        }
        return out;
    }

    // ─────────────────────────── 耗材 ───────────────────────────

    private int scanConsumables(List<Action> actions) {
        RoleSession stockman = pool.one("supplies");
        if (stockman == null) {
            actions.add(new Action("CONSUMABLE", "耗材采购",
                    "缺物资库管员岗位（supplies），本轮未巡检耗材库存", false));
            return 0;
        }
        List<ConItem> items = loadConsumables(stockman);
        if (items.isEmpty()) {
            return 0;
        }
        Map<Long, ConStock> stock = loadConsumableStock(stockman);
        Map<Long, Double> usage = loadConsumableUsage(stockman);
        List<Supplier> suppliers = loadSuppliers(stockman, 3);

        BizSimProperties.Journey cfg = props.getJourney();
        long now = System.currentTimeMillis();
        long cooldownMs = Math.max(1, cfg.getProcurementCooldownHours()) * 3600_000L;
        double coverDays = Math.max(1, cfg.getProcurementCoverDays());
        int budget = Math.max(1, cfg.getProcurementConsumableMax());

        List<ConItem> below = new ArrayList<>();
        for (ConItem it : items) {
            ConStock s = stock.get(it.id());
            double total = s == null ? 0 : s.total();
            double effective = s == null ? 0 : s.effective();
            double daily = usage.getOrDefault(it.id(), 0.0);
            int line = safeLine(it.retail());
            // 有出库的按天数算水位；没出库的不动销，不替它补
            boolean lowWater = daily > 0 && total < daily * coverDays;
            // 有批次 30 天内到期、远期又撑不到安全线：到期后会断档，必须提前采
            boolean expiringGap = total > effective && effective < line;
            if (!lowWater && !expiringGap) {
                continue;
            }
            if (daily <= 0 && total <= 0) {
                continue;
            }
            below.add(it);
        }
        if (below.isEmpty()) {
            return items.size();
        }
        below.sort(Comparator.comparingDouble(it -> {
            ConStock s = stock.get(it.id());
            return s == null ? 0 : s.total();
        }));

        int made = 0;
        for (ConItem it : below) {
            if (made >= budget) {
                break;
            }
            Long last = lastActionAt.get("CONSUMABLE:" + it.id());
            if (last != null && now - last < cooldownMs) {
                continue;
            }
            ConStock s = stock.get(it.id());
            double total = s == null ? 0 : s.total();
            double effective = s == null ? 0 : s.effective();
            double daily = usage.getOrDefault(it.id(), 0.0);
            int line = safeLine(it.retail());
            double target = Math.max(daily * (coverDays + 7), line);
            double usable = Math.min(total, effective);
            int quantity = Math.max(1, (int) Math.ceil(target - usable));
            // 同上：单品种一次最多备到 30 天出库量，避免一次大额领用把补货量顶到天量
            int cap = (int) Math.ceil(Math.max(daily * 30, line * 3d));
            quantity = Math.min(quantity, Math.max(line, cap));
            Action a = restockConsumable(stockman, it, s, quantity,
                    describeConsumable(total, effective, daily, target), suppliers);
            actions.add(a);
            if (a.ok()) {
                lastActionAt.put("CONSUMABLE:" + it.id(), now);
                made++;
            }
        }
        return items.size();
    }

    private String describeConsumable(double total, double effective, double daily, double target) {
        StringBuilder sb = new StringBuilder();
        if (daily > 0) {
            sb.append(String.format("在库 %s，日均出库 %.1f，够 %.1f 天", fmt(total), daily, total / daily));
        } else {
            sb.append(String.format("在库 %s，近期无出库", fmt(total)));
        }
        if (effective + 0.001 < total) {
            sb.append(String.format("；其中 %s 在 %d 天内到期，远期只剩 %s",
                    fmt(total - effective), NEAR_EXPIRY_DAYS, fmt(effective)));
        }
        sb.append(String.format("；补到 %s", fmt(target)));
        return sb.toString();
    }

    /** 耗材采购到货＝建一个新批号入库（HIS 的耗材没有采购单，到货即建批，这是现有真实口径）。 */
    private Action restockConsumable(RoleSession stockman, ConItem it, ConStock s, int quantity,
                                     String reason, List<Supplier> suppliers) {
        String supplier = s != null && s.supplier() != null && !s.supplier().isBlank()
                ? s.supplier()
                : (suppliers.isEmpty() ? "" : suppliers.get((int) (it.id() % suppliers.size())).name());
        double cost = s != null && s.costPrice() > 0 ? s.costPrice() : Math.round(it.retail() * 0.62 * 100) / 100.0;
        int months = it.retail() >= 1000 ? 60 : 36;
        LocalDate today = LocalDate.now();

        ObjectNode body = http.mapper().createObjectNode();
        body.put("consumableId", it.id());
        body.put("batchNo", batchNo("HC", it.id()));
        body.put("productionDate", today.toString());
        body.put("expiryDate", today.plusMonths(months).toString());
        body.put("quantity", quantity);
        body.put("costPrice", cost);
        body.put("location", s != null && s.location() != null && !s.location().isBlank()
                ? s.location() : (it.retail() >= 1000 ? "高值耗材柜A-01" : "耗材库房A-01"));
        body.put("supplier", supplier);

        CallResult r = http.post("/supplies/stockUpsert", stockman.token(), body.toString());
        if (r.bizCode() != 200) {
            return new Action("CONSUMABLE", it.name(), reason + "；建批失败：" + r.message(), false);
        }
        return new Action("CONSUMABLE", it.name(),
                reason + "；已按采购到货建批 " + quantity + it.unit() + "（供应商：" + supplier + "）", true);
    }

    private List<ConItem> loadConsumables(RoleSession stockman) {
        CallResult r = http.get("/supplies/consumable/selectList", stockman.token());
        List<ConItem> out = new ArrayList<>();
        if (r.bizCode() != 200 || r.data() == null || !r.data().isArray()) {
            log.warn("取耗材字典失败：{} {}", r.bizCode(), r.message());
            return out;
        }
        for (JsonNode n : r.data()) {
            long id = n.path("id").asLong(0);
            if (id <= 0) {
                continue;
            }
            out.add(new ConItem(id, n.path("consumableCode").asText(""), n.path("consumableName").asText(""),
                    n.path("unit").asText(""), n.path("retailPrice").asDouble(0)));
        }
        return out;
    }

    private Map<Long, ConStock> loadConsumableStock(RoleSession stockman) {
        Map<Long, double[]> sums = new LinkedHashMap<>();
        Map<Long, String[]> meta = new HashMap<>();
        LocalDate horizon = LocalDate.now().plusDays(NEAR_EXPIRY_DAYS);
        for (int page = 1; page <= MAX_PAGES; page++) {
            ObjectNode q = http.mapper().createObjectNode();
            q.put("pageNum", page);
            q.put("pageSize", PAGE_SIZE);
            CallResult r = http.post("/supplies/stockListPage", stockman.token(), q.toString());
            if (r.bizCode() != 200) {
                log.warn("取耗材库存失败：{} {}", r.bizCode(), r.message());
                break;
            }
            JsonNode records = r.data().path("records");
            if (!records.isArray() || records.size() == 0) {
                break;
            }
            for (JsonNode n : records) {
                long cid = n.path("consumableId").asLong(0);
                if (cid <= 0) {
                    continue;
                }
                LocalDate exp = date(n.path("expiryDate").asText(""));
                if (exp != null && exp.isBefore(LocalDate.now())) {
                    continue;
                }
                double qty = Math.max(0, n.path("quantity").asDouble(0));
                double[] s = sums.computeIfAbsent(cid, k -> new double[3]);
                s[0] += qty;
                if (exp == null || !exp.isBefore(horizon)) {
                    s[1] += qty;
                }
                s[2] = Math.max(s[2], n.path("costPrice").asDouble(0));
                String[] m = meta.computeIfAbsent(cid, k -> new String[2]);
                if (m[0] == null || m[0].isBlank()) {
                    m[0] = n.path("supplier").asText("");
                }
                if (m[1] == null || m[1].isBlank()) {
                    m[1] = n.path("location").asText("");
                }
            }
            long total = r.data().path("total").asLong(records.size());
            if ((long) page * PAGE_SIZE >= total) {
                break;
            }
        }
        Map<Long, ConStock> out = new LinkedHashMap<>();
        for (Map.Entry<Long, double[]> e : sums.entrySet()) {
            double[] s = e.getValue();
            String[] m = meta.getOrDefault(e.getKey(), new String[]{"", ""});
            out.put(e.getKey(), new ConStock(s[0], s[1], m[0], m[1], s[2]));
        }
        return out;
    }

    /**
     * 近 N 天耗材出库摊成日均。
     * 用库存流水（changeType=2 出库）而不是科室领用台账：领用台账受科室数据权限收口，
     * 库管账号只能看到自己科室的领用，全院消耗会被严重低估；流水是库房维度的，医院全域可见。
     */
    private Map<Long, Double> loadConsumableUsage(RoleSession stockman) {
        int days = Math.max(1, props.getJourney().getProcurementUsageDays());
        LocalDate cutoff = LocalDate.now().minusDays(days);
        Map<Long, Double> sums = new HashMap<>();
        for (int page = 1; page <= MAX_PAGES; page++) {
            ObjectNode q = http.mapper().createObjectNode();
            q.put("pageNum", page);
            q.put("pageSize", PAGE_SIZE);
            q.put("changeType", 2);
            CallResult r = http.post("/supplies/stockLogListPage", stockman.token(), q.toString());
            if (r.bizCode() != 200) {
                log.warn("取耗材领用台账失败：{} {}", r.bizCode(), r.message());
                break;
            }
            JsonNode records = r.data().path("records");
            if (!records.isArray() || records.size() == 0) {
                break;
            }
            boolean reachedCutoff = false;
            for (JsonNode n : records) {
                LocalDate at = date(n.path("createTime").asText(""));
                if (at == null || at.isBefore(cutoff)) {
                    reachedCutoff = true;
                    continue;
                }
                long cid = n.path("consumableId").asLong(0);
                double moved = Math.abs(n.path("changeQuantity").asDouble(0));
                if (cid > 0 && moved > 0) {
                    sums.merge(cid, moved, Double::sum);
                }
            }
            if (reachedCutoff) {
                break;
            }
            long total = r.data().path("total").asLong(records.size());
            if ((long) page * PAGE_SIZE >= total) {
                break;
            }
        }
        Map<Long, Double> daily = new HashMap<>();
        for (Map.Entry<Long, Double> e : sums.entrySet()) {
            daily.put(e.getKey(), e.getValue() / days);
        }
        return daily;
    }

    /** 耗材安全线按单价分档：贵的少备、便宜的按大包装备。 */
    private static int safeLine(double retail) {
        if (retail >= 1000) {
            return 2;
        }
        if (retail >= 300) {
            return 8;
        }
        if (retail >= 50) {
            return 40;
        }
        if (retail >= 5) {
            return 200;
        }
        return 400;
    }

    // ─────────────────────────── 设备 ───────────────────────────

    /**
     * 设备采购建议：报废的按同配置补置，长期停用且维保/计量失效的评估更换。
     * HIS 目前没有设备采购单接口，这里只产出建议写留痕，不替设备科下单。
     */
    private int scanEquipment(List<Action> actions) {
        RoleSession asset = pool.one("asset");
        if (asset == null) {
            return 0;
        }
        int scanned = 0;
        long now = System.currentTimeMillis();
        long cooldownMs = 30L * 24 * 3600_000L;
        LocalDate today = LocalDate.now();

        for (int page = 1; page <= MAX_PAGES; page++) {
            ObjectNode q = http.mapper().createObjectNode();
            q.put("pageNum", page);
            q.put("pageSize", PAGE_SIZE);
            CallResult r = http.post("/equipment/equipment/listPage", asset.token(), q.toString());
            if (r.bizCode() != 200) {
                log.warn("取设备台账失败：{} {}", r.bizCode(), r.message());
                break;
            }
            JsonNode records = r.data().path("records");
            if (!records.isArray() || records.size() == 0) {
                break;
            }
            for (JsonNode n : records) {
                scanned++;
                long id = n.path("id").asLong(0);
                int status = n.path("status").asInt(0);
                String name = n.path("equipmentName").asText("");
                String code = n.path("equipmentCode").asText("");
                String dept = n.path("deptName").asText("");
                LocalDate purchase = date(n.path("purchaseDate").asText(""));
                LocalDate nextMaintain = date(n.path("nextMaintainDate").asText(""));
                boolean meteringExpired = n.path("meteringExpired").asBoolean(false);

                String reason = null;
                if (status == 4) {
                    reason = String.format("已报废（%s，%s，%s 购置），需按同配置补置 1 台",
                            code, dept, purchase == null ? "年份不详" : purchase.toString());
                } else if (status == 2) {
                    long overdue = nextMaintain == null ? 999 : today.toEpochDay() - nextMaintain.toEpochDay();
                    if (meteringExpired || overdue > 90) {
                        reason = String.format("停用且%s，建议评估更换或补置",
                                meteringExpired ? "计量已过期" : "维保逾期 " + overdue + " 天");
                    }
                }
                if (reason == null || id <= 0) {
                    continue;
                }
                Long last = lastActionAt.get("EQUIPMENT:" + id);
                if (last != null && now - last < cooldownMs) {
                    continue;
                }
                lastActionAt.put("EQUIPMENT:" + id, now);
                actions.add(new Action("EQUIPMENT", name + "（" + code + "）", reason + "；已生成设备采购建议", true));
            }
            long total = r.data().path("total").asLong(records.size());
            if ((long) page * PAGE_SIZE >= total) {
                break;
            }
        }
        return scanned;
    }

    // ─────────────────────────── 公共 ───────────────────────────

    private List<Supplier> loadSuppliers(RoleSession user, int type) {
        CallResult r = http.post("/supplier/selectList?supplierType=" + type, user.token(), "{}");
        List<Supplier> out = new ArrayList<>();
        if (r.bizCode() != 200 || r.data() == null || !r.data().isArray()) {
            log.warn("取供应商失败（type={}）：{} {}", type, r.bizCode(), r.message());
            return out;
        }
        for (JsonNode n : r.data()) {
            long id = n.path("supplierId").asLong(0);
            String name = n.path("supplierName").asText("");
            // 验证/测试数据不进采购单，否则台账一眼假
            if (id <= 0 || name.contains("验证") || name.contains("测试") || name.contains("G9UI")) {
                continue;
            }
            out.add(new Supplier(id, name));
        }
        return out;
    }

    private static LocalDate date(String text) {
        if (text == null || text.length() < 10) {
            return null;
        }
        try {
            return LocalDate.parse(text.substring(0, 10));
        } catch (Exception e) {
            return null;
        }
    }

    private static LocalDateTime time(String text) {
        if (text == null || text.length() < 19) {
            return null;
        }
        try {
            return LocalDateTime.parse(text.substring(0, 19).replace(' ', 'T'));
        } catch (Exception e) {
            return null;
        }
    }

    private static String fmt(double v) {
        return v == Math.floor(v) ? String.valueOf((long) v) : String.format("%.1f", v);
    }
}
