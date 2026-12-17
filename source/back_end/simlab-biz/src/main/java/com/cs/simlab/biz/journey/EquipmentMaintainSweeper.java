package com.cs.simlab.biz.journey;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 设备维保巡检：每天由设备科把「到了保养周期」的机器过一遍，真到期的登记保养记录。
 *
 * <p>为什么要有这一条：HIS 的设备档案里「下次维保日期」= 最近维保日期 + 维保周期，
 * 是现算的；只要没人登记保养，逾期天数就一天天往上涨，大屏上永远一片红。
 * 真实医院这件事是人做的（设备科按排期上门保养，登记保养记录、写处理结果），
 * 仿真里也必须由一次真实动作来推动，不能靠改档案日期把红字抹掉。
 *
 * <p>口径：
 * <ul>
 *   <li>只保养「在用」设备（停用/维修中/报废不在排期里）；</li>
 *   <li>按逾期天数从长到短，一轮最多 {@link #MAX_PER_RUN} 台——真实设备科一天也做不了几十台；</li>
 *   <li>同一台设备 {@link #COOLDOWN_DAYS} 天内不重复登记，避免刷记录；</li>
 *   <li>保养费用按购置价的 1.2% 计（在保设备免费，但档案不区分，统一按小额耗材+人工记）。</li>
 * </ul>
 */
public final class EquipmentMaintainSweeper {

    private static final Logger log = LoggerFactory.getLogger(EquipmentMaintainSweeper.class);

    /** HIS 分页上限 200，写大了也会被夹回来。 */
    private static final int PAGE_SIZE = 200;
    private static final int MAX_PAGES = 10;
    /** 一轮最多登记几台：设备科一天的真实产能。 */
    private static final int MAX_PER_RUN = 8;
    /** 同一台设备重复登记的冷却天数。 */
    private static final int COOLDOWN_DAYS = 20;
    private static final int MAINTAIN_TYPE_KEEP = 1;

    private final BizSimProperties props;
    private final JsonHttp http;
    private final RolePool pool;

    /** 上次登记时间（设备 id → 毫秒），给重复触发降温。 */
    private final Map<Long, Long> lastActionAt = new HashMap<>();

    /** 扫描时顺手记下的购置价（设备 id → 元），费用计算用，不额外查一次档案。 */
    private final Map<Long, Double> purchasePrices = new HashMap<>();

    public EquipmentMaintainSweeper(BizSimProperties props, JsonHttp http, RolePool pool) {
        this.props = props;
        this.http = http;
        this.pool = pool;
    }

    /** 一条动作：一台设备的保养登记。 */
    public record Action(String subject, String detail, boolean ok) {
    }

    /** 一轮巡检的汇总。{@code skipped} 非空表示这一轮没跑（缺设备科岗位或台账取不到）。 */
    public record Report(int scanned, int due, int maintained, List<Action> actions, String skipped) {
        public long failed() {
            return actions.stream().filter(a -> !a.ok()).count();
        }
    }

    private record Due(long id, String code, String name, String dept, int cycleDays,
                       long overdueDays, LocalDate next) {
    }

    public synchronized Report sweep() {
        RoleSession asset = pool.one("asset");
        if (asset == null) {
            return new Report(0, 0, 0, List.of(), "缺设备科岗位（asset），维保巡检无法登记");
        }
        List<Due> dues = new ArrayList<>();
        int scanned = loadDue(asset, dues);
        if (scanned <= 0) {
            return new Report(0, 0, 0, List.of(), "设备台账取不到，本轮跳过");
        }
        if (dues.isEmpty()) {
            log.info("设备维保巡检：{} 台在用设备，没有到期的", scanned);
            return new Report(scanned, 0, 0, List.of(), null);
        }
        dues.sort(Comparator.comparingLong(Due::overdueDays).reversed());

        LocalDate today = LocalDate.now();
        long now = System.currentTimeMillis();
        long cooldownMs = COOLDOWN_DAYS * 24 * 3600_000L;
        List<Action> actions = new ArrayList<>();
        int maintained = 0;
        int considered = 0;
        for (Due d : dues) {
            if (maintained >= MAX_PER_RUN) {
                break;
            }
            considered++;
            Long last = lastActionAt.get(d.id());
            if (last != null && now - last < cooldownMs) {
                continue;
            }
            Action a = keep(asset, d, today);
            actions.add(a);
            if (a.ok()) {
                lastActionAt.put(d.id(), now);
                maintained++;
            }
        }
        log.info("设备维保巡检：在用 {} 台，到期 {} 台，本轮登记保养 {} 台（候选 {} 台）",
                scanned, dues.size(), maintained, considered);
        return new Report(scanned, dues.size(), maintained, actions, null);
    }

    /** 登记一次周期保养，顺带把下次维保日期推到「今天 + 周期」。 */
    private Action keep(RoleSession asset, Due d, LocalDate today) {
        ObjectNode body = http.mapper().createObjectNode();
        body.put("equipmentId", d.id());
        body.put("maintainType", MAINTAIN_TYPE_KEEP);
        body.put("maintainDate", today.toString());
        body.put("nextMaintainDate", today.plusDays(Math.max(30, d.cycleDays())).toString());
        body.put("cost", costOf(d));
        body.put("handleResult", "按维保周期保养：清洁除尘、功能与安全性能检查，附件齐全，运行正常");
        body.put("maintainResult", 1);
        CallResult r = http.post("/equipment/maintain/create", asset.token(), body.toString());
        String subject = d.name() + "（" + d.code() + "）";
        if (r.bizCode() != 200) {
            return new Action(subject, "保养登记失败：" + r.message(), false);
        }
        return new Action(subject, String.format("%s 逾期 %d 天（原计划 %s），已登记保养，下次 %s",
                d.dept().isBlank() ? "使用科室" : d.dept(), d.overdueDays(), d.next(),
                today.plusDays(Math.max(30, d.cycleDays()))), true);
    }

    /**
     * 保养费用：有购置价按 1.2%（含耗材+人工）；
     * 档案没价格（院内自制/捐赠/老台账）按设备类别给基线，外委校准的设备本来就贵，不能记 0 元。
     */
    private double costOf(Due d) {
        double price = purchasePrices.getOrDefault(d.id(), 0.0);
        if (price > 0) {
            return Math.max(20, Math.round(price * 0.012 * 100) / 100.0);
        }
        String n = d.name();
        if (n.contains("彩超") || n.contains("超声") || n.contains("内镜")
                || n.contains("支气管镜") || n.contains("心电图")) {
            return 1200;
        }
        if (n.contains("呼吸机") || n.contains("麻醉") || n.contains("血气")) {
            return 800;
        }
        if (n.contains("监护") || n.contains("除颤")) {
            return 260;
        }
        if (n.contains("输液泵") || n.contains("注射泵") || n.contains("营养泵") || n.contains("雾化")) {
            return 120;
        }
        return 80;
    }

    /**
     * 扫在用设备，把「下次维保日期已过」的收进 {@code dues}。
     *
     * @return 扫到的在用设备台数（0 表示台账取不到，这轮不能当「没有到期」处理）
     */
    private int loadDue(RoleSession asset, List<Due> dues) {
        LocalDate today = LocalDate.now();
        int scanned = 0;
        for (int page = 1; page <= MAX_PAGES; page++) {
            ObjectNode q = http.mapper().createObjectNode();
            q.put("pageNum", page);
            q.put("pageSize", PAGE_SIZE);
            CallResult r = http.post("/equipment/equipment/listPage", asset.token(), q.toString());
            if (r.bizCode() != 200) {
                log.warn("维保巡检取设备台账失败：{} {}", r.bizCode(), r.message());
                return scanned;
            }
            JsonNode records = r.data().path("records");
            if (!records.isArray() || records.size() == 0) {
                break;
            }
            for (JsonNode n : records) {
                if (n.path("status").asInt(0) != 1) {
                    continue;
                }
                scanned++;
                long id = n.path("id").asLong(0);
                if (id <= 0) {
                    continue;
                }
                int cycle = n.path("maintainCycleDays").asInt(0);
                LocalDate next = date(n.path("nextMaintainDate").asText(""));
                if (next == null) {
                    continue;
                }
                long overdue = today.toEpochDay() - next.toEpochDay();
                if (overdue <= 0) {
                    continue;
                }
                purchasePrices.put(id, n.path("purchasePrice").asDouble(0));
                dues.add(new Due(id, n.path("equipmentCode").asText(""),
                        n.path("equipmentName").asText(""), n.path("deptName").asText(""),
                        cycle, overdue, next));
            }
            long total = r.data().path("total").asLong(records.size());
            if ((long) page * PAGE_SIZE >= total) {
                break;
            }
        }
        return scanned;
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
}
