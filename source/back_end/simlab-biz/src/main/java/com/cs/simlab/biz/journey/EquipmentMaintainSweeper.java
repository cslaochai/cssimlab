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
import java.util.List;

/**
 * 设备维保巡检：设备科一天的完整闭环——领派工单 → 完工登记（没有单就先按到期计划派工）。
 *
 * <p>为什么要有这一条：HIS 的设备维保走「年度计划 → 派工单 → 完工登记」，只有完工登记会
 * 生成维保记录并把设备档案的最近维保日期往前推。计划躺在库里不派工、派了工不完工，
 * 逾期天数就一天天往上涨，大屏上永远一片红。真实医院这件事是人做的，
 * 仿真里也必须由真实动作推动，不能靠改档案日期把红字抹掉。
 *
 * <p>口径：
 * <ul>
 *   <li>只做「已派工」的工单（status=2），做完即完工登记；</li>
 *   <li>手上没有单，就从「已到期且待执行」的年度计划里派工，再完工——一次派一天的量；</li>
 *   <li>一轮最多 {@link #MAX_PER_RUN} 台：真实设备科一天做不了几十台；</li>
 *   <li>完工费用取计划预算（预算就是这次保养的预估费用），没预算按设备类别基线。</li>
 * </ul>
 */
public final class EquipmentMaintainSweeper {

    private static final Logger log = LoggerFactory.getLogger(EquipmentMaintainSweeper.class);

    /** HIS 分页上限 200，写大了也会被夹回来。 */
    private static final int PAGE_SIZE = 50;
    /** 一轮最多完工几台：设备科一天的真实产能。 */
    private static final int MAX_PER_RUN = 8;

    private final BizSimProperties props;
    private final JsonHttp http;
    private final RolePool pool;

    public EquipmentMaintainSweeper(BizSimProperties props, JsonHttp http, RolePool pool) {
        this.props = props;
        this.http = http;
        this.pool = pool;
    }

    /** 一条动作：一台设备的派工或完工。 */
    public record Action(String subject, String detail, boolean ok) {
    }

    /** 一轮巡检的汇总。{@code skipped} 非空表示这一轮没跑（缺设备科岗位或取不到单）。 */
    public record Report(int scanned, int due, int maintained, int assigned, List<Action> actions, String skipped) {
        public long failed() {
            return actions.stream().filter(a -> !a.ok()).count();
        }
    }

    private record Order(long id, String no, String code, String name, String planDate) {
    }

    private record Plan(long id, String code, String name, String dept, String planDate) {
    }

    public synchronized Report sweep() {
        RoleSession asset = pool.one("asset");
        if (asset == null) {
            return new Report(0, 0, 0, 0, List.of(), "缺设备科岗位（asset），维保巡检无法执行");
        }
        List<Action> actions = new ArrayList<>();
        int assigned = 0;

        List<Order> orders = loadOrders(asset, MAX_PER_RUN);
        int dueCount = orders.size();
        // 手上没单（或不够一天的量）：从到期的年度计划里派工，再把这些单做完
        if (orders.size() < MAX_PER_RUN) {
            List<Plan> plans = loadDuePlans(asset, MAX_PER_RUN - orders.size());
            dueCount = plans.size();
            if (!plans.isEmpty()) {
                assigned = assign(asset, plans, actions);
                orders = loadOrders(asset, MAX_PER_RUN);
            }
        }
        if (orders.isEmpty()) {
            log.info("设备维保巡检：没有可执行的派工单（到期计划 {} 条）", dueCount);
            return new Report(0, dueCount, 0, assigned, actions, null);
        }

        LocalDate today = LocalDate.now();
        int finished = 0;
        for (Order o : orders) {
            Action a = finish(asset, o, today);
            actions.add(a);
            if (a.ok()) {
                finished++;
            }
        }
        log.info("设备维保巡检：到期计划 {} 条，新派工 {} 单，本轮完工 {} 台", dueCount, assigned, finished);
        return new Report(orders.size(), dueCount, finished, assigned, actions, null);
    }

    /** 已派工的工单（status=2），按计划日期早的优先。 */
    private List<Order> loadOrders(RoleSession asset, int limit) {
        ObjectNode q = http.mapper().createObjectNode();
        q.put("status", 2);
        q.put("pageNum", 1);
        q.put("pageSize", Math.max(1, Math.min(PAGE_SIZE, limit)));
        CallResult r = http.post("/equipment/maintain/order/listPage", asset.token(), q.toString());
        if (r.bizCode() != 200) {
            log.warn("维保巡检取派工单失败：{} {}", r.bizCode(), r.message());
            return List.of();
        }
        List<Order> list = new ArrayList<>();
        for (JsonNode n : r.data().path("records")) {
            long id = n.path("id").asLong(0);
            if (id <= 0) {
                continue;
            }
            list.add(new Order(id, n.path("orderNo").asText(""), n.path("equipmentCode").asText(""),
                    n.path("equipmentName").asText(""), n.path("planDate").asText("")));
        }
        return list;
    }

    /** 已到期且待执行的年度计划（overdueOnly：planDate < 今天）。 */
    private List<Plan> loadDuePlans(RoleSession asset, int limit) {
        ObjectNode q = http.mapper().createObjectNode();
        q.put("status", 1);
        q.put("overdueOnly", true);
        q.put("pageNum", 1);
        q.put("pageSize", Math.max(1, Math.min(PAGE_SIZE, limit)));
        CallResult r = http.post("/equipment/maintain/plan/listPage", asset.token(), q.toString());
        if (r.bizCode() != 200) {
            log.warn("维保巡检取到期计划失败：{} {}", r.bizCode(), r.message());
            return List.of();
        }
        List<Plan> list = new ArrayList<>();
        for (JsonNode n : r.data().path("records")) {
            long id = n.path("id").asLong(0);
            if (id <= 0) {
                continue;
            }
            list.add(new Plan(id, n.path("equipmentCode").asText(""), n.path("equipmentName").asText(""),
                    n.path("deptName").asText(""), n.path("planDate").asText("")));
        }
        return list;
    }

    private int assign(RoleSession asset, List<Plan> plans, List<Action> actions) {
        var body = http.mapper().createObjectNode();
        var ids = body.putArray("planIds");
        plans.forEach(p -> ids.add(p.id()));
        CallResult r = http.post("/equipment/maintain/order/assign", asset.token(), body.toString());
        if (r.bizCode() != 200) {
            actions.add(new Action("维保派工", "派工失败：" + r.message(), false));
            return 0;
        }
        int n = r.data().asInt(0);
        for (Plan p : plans) {
            actions.add(new Action(p.name() + "（" + p.code() + "）",
                    String.format("%s 计划 %s 到期，已派工", p.dept().isBlank() ? "使用科室" : p.dept(), p.planDate()), true));
        }
        return n;
    }

    /** 完工登记：HIS 侧生成维保记录、回写最近维保日期、把计划置已完成。 */
    private Action finish(RoleSession asset, Order o, LocalDate today) {
        ObjectNode body = http.mapper().createObjectNode();
        body.put("orderId", o.id());
        body.put("finishDate", today.toString());
        body.put("maintainResult", 1);
        body.put("handleResult", "按维保周期保养：清洁除尘、功能与安全性能检查，附件齐全，运行正常");
        CallResult r = http.post("/equipment/maintain/order/finish", asset.token(), body.toString());
        String subject = o.name() + "（" + o.code() + "）";
        if (r.bizCode() != 200) {
            return new Action(subject, "完工登记失败：" + r.message(), false);
        }
        return new Action(subject, String.format("工单 %s（计划 %s）已完工，维保记录已生成", o.no(), o.planDate()), true);
    }
}
