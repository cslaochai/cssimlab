package com.cs.simlab.biz.journey;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 主数据缓存：当日号源、可用药品、检验/检查项目。
 *
 * <p>全链路造数不能写死 ID。号源每天变、药品下架、项目改价，写死的 ID 在真实库里活不过一周。
 * 这里在启动和补号时各刷一次，之后每张挂号单都从真实号源池里取——顺带把「手工填变量池」
 * 这个运维动作彻底去掉。
 */
public final class MasterDataService {

    private static final Logger log = LoggerFactory.getLogger(MasterDataService.class);

    private final BizSimProperties props;
    private final JsonHttp http;
    private final ScheduleSeeder seeder;

    private volatile List<SlotInfo> slots = new ArrayList<>();
    private volatile Drug drug;
    private volatile Item labItem;

    public MasterDataService(BizSimProperties props, JsonHttp http) {
        this.props = props;
        this.http = http;
        this.seeder = new ScheduleSeeder(props, http);
    }

    /** 刷一遍当日号源；不足低水位时补排班并重新取。 */
    public synchronized void refreshSlots(RoleSession admin, RoleSession scheduler, RoleSession outpatient) {
        RoleSession reader = scheduler != null ? scheduler : admin;
        if (reader == null) {
            log.warn("没有排班岗位，跳过号源刷新");
            return;
        }
        LocalDate today = LocalDate.now();
        BizSimProperties.Journey cfg = props.getJourney();
        List<SlotInfo> got = fetchSlots(reader, cfg.getDeptId(), today);
        if (got.size() < cfg.getLowWaterSource()) {
            log.info("当日可用号源 {} 个，低于低水位 {}，先补排班", got.size(), cfg.getLowWaterSource());
            seeder.ensureTodaySchedule(reader, outpatient, today);
            got = fetchSlots(reader, cfg.getDeptId(), today);
            if (got.size() < cfg.getLowWaterSource() && seeder.topUpSource(reader, today)) {
                // 排班都在，只是号被打光：加号比新开班次更贴近真实门诊（加号摊到原号段）
                got = fetchSlots(reader, cfg.getDeptId(), today);
            }
        }
        slots = got;
        log.info("号源池就绪：{} 个（科室 {}）", got.size(), cfg.getDeptName());
    }

    /**
     * 压测跑到号源见底时现补：加号 + 重刷号源池。节流 20 秒，避免并发线程同时各补一轮。
     */
    public synchronized boolean growCapacity(RoleSession scheduler, RoleSession outpatient) {
        if (System.currentTimeMillis() - lastGrowAt < 20_000L) {
            return false;
        }
        lastGrowAt = System.currentTimeMillis();
        if (scheduler == null) {
            return false;
        }
        boolean grown = seeder.topUpSource(scheduler, LocalDate.now());
        refreshSlots(null, scheduler, outpatient);
        return grown;
    }

    private volatile long lastGrowAt;

    /**
     * 不受 20 秒节流限制的补能：边角用例一轮要挂好几次号，号池见底必须立刻补，
     * 否则「测出来的失败」其实是号源打光，不是被测行为。
     */
    public synchronized boolean growCapacityNow(RoleSession scheduler, RoleSession outpatient) {
        if (scheduler == null) {
            return false;
        }
        boolean grown = seeder.topUpSource(scheduler, LocalDate.now());
        refreshSlots(null, scheduler, outpatient);
        return grown;
    }

    private List<SlotInfo> fetchSlots(RoleSession admin, long deptId, LocalDate date) {
        ObjectNode q = http.mapper().createObjectNode();
        q.put("deptId", deptId);
        q.put("visitDate", date.toString());
        CallResult list = http.post("/schedule/selectList", admin.token(), q.toString());
        List<SlotInfo> out = new ArrayList<>();
        if (list.bizCode() != 200) {
            log.warn("取排班下拉失败：{} {}", list.bizCode(), list.message());
            return out;
        }
        for (JsonNode n : list.data()) {
            long scheduleId = n.path("id").asLong();
            int available = n.path("availableSource").asInt(0);
            if (scheduleId <= 0 || available <= 0) {
                continue;
            }
            long doctorId = n.path("doctorId").asLong();
            String doctorName = n.path("doctorName").asText("");
            long dDeptId = n.path("deptId").asLong(deptId);
            String deptName = n.path("deptName").asText(props.getJourney().getDeptName());
            CallResult slotR = http.get("/schedule/slotList?scheduleId=" + scheduleId, admin.token());
            boolean added = false;
            if (slotR.bizCode() == 200) {
                for (JsonNode s : slotR.data()) {
                    int left = s.path("availableSource").asInt(0);
                    if (left <= 0) {
                        continue;
                    }
                    out.add(new SlotInfo(scheduleId, s.path("id").asLong(), s.path("startTime").asText(""),
                            dDeptId, deptName, doctorId, doctorName));
                    added = true;
                }
            }
            if (!added) {
                // 号段还没生成：只带排班号也能挂号，后端按排班放号
                out.add(new SlotInfo(scheduleId, 0, "", dDeptId, deptName, doctorId, doctorName));
            }
        }
        return out;
    }

    private final java.util.concurrent.atomic.AtomicInteger slotCursor = new java.util.concurrent.atomic.AtomicInteger();

    /**
     * 挂号取号段：优先取「和现在这个钟点最接近」的号段——真实门诊里患者来到就挂最近的号，
     * 不是把上午的号挂到下午去。离得太远（超过两小时）的号段才退回轮转。
     */
    public SlotInfo nextSlot() {
        return nextSlot(java.util.Set.of());
    }

    /** 带排除集的取号段：约满的号段记下来，别反复撞同一个。 */
    public SlotInfo nextSlot(java.util.Set<Long> excludedSlotIds) {
        List<SlotInfo> list = slots;
        if (list.isEmpty()) {
            return null;
        }
        LocalTime now = LocalTime.now();
        SlotInfo best = null;
        long bestGap = Long.MAX_VALUE;
        for (SlotInfo s : list) {
            if (s.slotId() > 0 && excludedSlotIds.contains(s.slotId())) {
                continue;
            }
            if (s.slotTime().isBlank()) {
                continue;
            }
            LocalTime at;
            try {
                String t = s.slotTime().length() > 5 ? s.slotTime().substring(0, 5) : s.slotTime();
                at = LocalTime.parse(t);
            } catch (Exception e) {
                continue;
            }
            long gap = Math.abs(java.time.Duration.between(now, at).toMinutes());
            if (gap < bestGap) {
                bestGap = gap;
                best = s;
            }
        }
        if (best != null && bestGap <= 120) {
            return best;
        }
        int i = Math.floorMod(slotCursor.getAndIncrement(), list.size());
        return list.get(i);
    }

    public int slotCount() {
        return slots.size();
    }

    public Drug drug(RoleSession admin) {
        if (drug != null) {
            return drug;
        }
        BizSimProperties.Journey cfg = props.getJourney();
        if (cfg.getDrugId() != null && cfg.getDrugId() > 0) {
            // 名称要留真：库存查询、补货、发药提示都靠它，空名称在库存列表里对不上号
            String name = "";
            CallResult one = http.get("/system/drug/getById?drugId=" + cfg.getDrugId(),
                    admin == null ? null : admin.token());
            if (one.bizCode() == 200) {
                name = one.data().path("drugName").asText("");
                drug = new Drug(cfg.getDrugId(), one.data().path("drugCode").asText(""), name,
                        one.data().path("specification").asText(""), one.data().path("unit").asText("盒"), "盒");
                return drug;
            }
            drug = new Drug(cfg.getDrugId(), "", "", "", "1", "盒");
            return drug;
        }
        CallResult r = http.get("/system/drug/selectList?drugType=1", admin == null ? null : admin.token());
        if (r.bizCode() == 200 && r.data().size() > 0) {
            JsonNode n = r.data().get(0);
            drug = new Drug(n.path("id").asLong(), n.path("drugCode").asText(""), n.path("drugName").asText(""),
                    n.path("specification").asText(""), n.path("unit").asText("盒"), "盒");
        }
        return drug;
    }

    public Item labItem(RoleSession admin) {
        if (labItem != null) {
            return labItem;
        }
        BizSimProperties.Journey cfg = props.getJourney();
        if (cfg.getLaboratoryItemId() != null && cfg.getLaboratoryItemId() > 0) {
            labItem = new Item(cfg.getLaboratoryItemId());
            return labItem;
        }
        CallResult r = http.get("/system/medical-item/laboratory/selectList", admin == null ? null : admin.token());
        if (r.bizCode() == 200 && r.data().size() > 0) {
            labItem = new Item(r.data().get(0).path("id").asLong());
        }
        return labItem;
    }

    /** 药房目录里的一味药。 */
    public record Drug(long id, String code, String name, String specification, String unit, String dispenseUnit) {
    }

    /** 检验/检查项目（只需要 id）。 */
    public record Item(long id) {
    }
}
