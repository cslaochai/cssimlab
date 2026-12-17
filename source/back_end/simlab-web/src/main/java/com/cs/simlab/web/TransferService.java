package com.cs.simlab.web;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.biz.journey.RolePool;
import com.cs.simlab.biz.journey.RoleSession;
import com.cs.simlab.biz.journey.TransferActor;
import com.cs.simlab.biz.journey.TransferActor.Act;
import com.cs.simlab.biz.journey.WardPicker;
import com.cs.simlab.common.http.CallResult;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 住院转科管理仿真：按天滚动造「转出科室医师发起 → 转入科室医师接收（或转出科室撤销）」。
 *
 * <p>为什么不是一个动作而是一条闭环：转科在 HIS 里是两张账号的事——
 * 发起（transferRecord/save）落在<b>转出科室</b>医师名下，接收（accept）必须用
 * <b>转入科室</b>医师的会话、按本科室数据范围动单；拿管理员或原科室医生代接收，页面上的
 * 「接收医生」就永远是同一个人，数据也假。所以每张单都由两边各自的账号走完。
 *
 * <p>按天真数据：每天补够日配额（{@code maxPerDay}），单张单子有真人耗时
 * （发起后等几分钟到十几分钟转入科室才看到并接收），也有转不成的（床位被占、家属改主意），
 * 挂太久没人接的由转出科室撤销，不会一直占着患者。
 *
 * <p>候选患者来自 HIS 在院名单里「入院满 minStayMinutes」的本科室患者；目标病区按
 * {@link WardPicker#fits} 卡年龄性别（新生儿/儿科/妇产），同类科室优先（内科转内科、
 * 外科转外科），少量转入重症医学科、ICU 患者转回普通病区。
 */
@Service
public class TransferService {

    private static final Logger log = LoggerFactory.getLogger(TransferService.class);
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private static final int SCAN_PAGE_SIZE = 200;
    private static final int ADMIT_PAGE_SIZE = 100;

    private final BizSimProperties props;
    private final JourneyService journey;
    private final TransferActor actor;

    /** 单步失败冷却：键是「动作@单据或患者ID」。 */
    private final Map<String, LocalDateTime> cooldown = new ConcurrentHashMap<>();
    /** 本轮观察：最近动作环形缓冲，给只读观察台用。 */
    private final Deque<Map<String, Object>> recent = new ArrayDeque<>();
    private final Map<String, Integer> todayCount = new LinkedHashMap<>();
    private LocalDate counterDate = LocalDate.now();
    private LocalDateTime lastRoundAt;
    private String lastNote = "";
    private int roundNo;

    /** 同一位患者一天只发起一次转科，别在同一天被来回倒腾。 */
    private final Map<Long, LocalDate> lastApplyDate = new ConcurrentHashMap<>();

    public TransferService(BizSimProperties props, JourneyService journey) {
        this.props = props;
        this.journey = journey;
        this.actor = new TransferActor(new com.cs.simlab.common.http.JsonHttp(props.getBaseUrl()));
    }

    private BizSimProperties.Transfer cfg() {
        return props.getTransfer();
    }

    // ── 主循环 ──────────────────────────────────────────────

    /**
     * 跑一轮：先消化待接收单（接收/撤销），再按日配额补发新转科申请。
     *
     * <p>顺序不能反：先把已经挂着的单子处理掉，再发新单——否则新单永远排在
     * 待接收列表前面，老单一直没人接。
     */
    public synchronized Map<String, Object> sweep() {
        Map<String, Object> out = new LinkedHashMap<>();
        BizSimProperties.Transfer c = cfg();
        lastRoundAt = LocalDateTime.now();
        roundNo++;
        resetDailyCounters();

        if (!c.isEnabled()) {
            out.put("skipped", "转科闭环已关闭（cs-sim.transfer.enabled=false）");
            lastNote = "已关闭";
            return out;
        }
        RolePool pool = ensurePool();
        if (pool == null || !pool.has("doctor")) {
            out.put("skipped", "岗位池还没就绪，下一轮再试");
            lastNote = "等待岗位池就绪";
            return out;
        }

        List<Map<String, Object>> actions = new ArrayList<>();
        int accepted = 0;
        int cancelled = 0;
        int applied = 0;
        int failed = 0;

        // ① 待接收单：全院扫出来（管理员），按科室范围扫不到时退回按医师科室逐个拉
        Scan scan = scanPending(pool);
        Set<Long> pendingAdmissions = new HashSet<>();
        for (JsonNode n : scan.pending) {
            long aid = TransferActor.longOf(n, "admissionId");
            if (aid > 0) {
                pendingAdmissions.add(aid);
            }
        }
        int[] proc = processPending(pool, scan.pending, actions);
        accepted += proc[0];
        cancelled += proc[1];
        failed += proc[2];

        // ② 按日配额滚动补新申请
        int[] made = createNew(pool, scan, pendingAdmissions, actions);
        applied += made[0];
        failed += made[1];

        out.put("round", roundNo);
        out.put("at", lastRoundAt.format(TS));
        out.put("pending", scan.pending.size());
        out.put("accepted", accepted);
        out.put("cancelled", cancelled);
        out.put("applied", applied);
        out.put("failed", failed);
        out.put("today", snapshotToday());
        out.put("actions", actions);
        lastNote = actions.isEmpty() ? "本轮无需推进" : String.valueOf(actions.get(actions.size() - 1).get("summary"));
        return out;
    }

    // ── 扫描待接收单 ────────────────────────────────────────

    private record Scan(boolean allDepts, List<JsonNode> pending) {
    }

    private Scan scanPending(RolePool pool) {
        RoleSession admin = pool.one("admin");
        if (admin != null) {
            admin = pool.reloginOrSelf(admin, cfg().getTokenRefreshMinutes());
            CallResult r = actor.pendingAll(admin.token(), SCAN_PAGE_SIZE);
            if (r.bizCode() == 200) {
                return new Scan(true, TransferActor.records(r.data()));
            }
            log.warn("转科全院扫描不可用（http={} / {} {}），退回按医师科室逐个拉",
                    r.httpStatus(), r.bizCode(), r.message());
        }
        // 退回路径：池里每位医师看自己科室（from/to 任一命中本科室就能看到），按单据 id 去重
        Map<Long, JsonNode> byId = new LinkedHashMap<>();
        Set<Long> depts = new LinkedHashSet<>();
        for (RoleSession s : pool.allDoctors()) {
            if (s.deptId() > 0) {
                depts.add(s.deptId());
            }
        }
        for (Long deptId : depts) {
            RoleSession doc = pool.loginDoctorForDept(deptId);
            if (doc == null) {
                continue;
            }
            doc = pool.reloginOrSelf(doc, cfg().getTokenRefreshMinutes());
            CallResult r = actor.pendingToDept(doc.token(), deptId, 50);
            if (r.bizCode() != 200) {
                continue;
            }
            for (JsonNode n : TransferActor.records(r.data())) {
                long id = TransferActor.longOf(n, "id");
                if (id > 0) {
                    byId.putIfAbsent(id, n);
                }
            }
        }
        return new Scan(false, new ArrayList<>(byId.values()));
    }

    // ── ① 处理待接收单：转入科室接收 / 转出科室撤销 ─────────────

    /** @return {接收成功数, 撤销成功数, 失败数} */
    private int[] processPending(RolePool pool, List<JsonNode> pending, List<Map<String, Object>> actions) {
        BizSimProperties.Transfer c = cfg();
        int accepted = 0;
        int cancelled = 0;
        int failed = 0;
        int processed = 0;
        LocalDateTime now = LocalDateTime.now();

        // 老的先处理
        List<JsonNode> list = new ArrayList<>(pending);
        list.sort(Comparator.comparing((JsonNode n) -> {
            LocalDateTime t = timeOf(n, "applyTime");
            return t == null ? LocalDateTime.MIN : t;
        }));

        int budget = Math.max(1, c.getMaxAcceptPerRound());
        for (JsonNode n : list) {
            if (processed >= budget) {
                break;
            }
            long id = TransferActor.longOf(n, "id");
            if (id <= 0) {
                continue;
            }
            String coolKey = "TRANSFER@" + id;
            if (cooled(coolKey)) {
                continue;
            }
            long fromDeptId = TransferActor.longOf(n, "fromDeptId");
            long toDeptId = TransferActor.longOf(n, "toDeptId");
            String transferNo = n.path("transferNo").asText("");
            String patientName = n.path("patientName").asText("");
            LocalDateTime applyAt = timeOf(n, "applyTime");
            boolean overdue = applyAt != null
                    && now.isAfter(applyAt.plusMinutes(Math.max(1, c.getOverdueCancelMinutes())));
            int roll = (int) Math.floorMod(id * 31 + 17, 100);
            boolean cancelByLot = roll < (int) Math.round(c.getCancelRatio() * 100);

            if (overdue || cancelByLot) {
                // 撤销是转出科室（申请人）的事：本科室医师会话
                RoleSession fromDoc = pool.loginDoctorForDept(fromDeptId);
                if (fromDoc == null) {
                    continue;
                }
                fromDoc = pool.reloginOrSelf(fromDoc, c.getTokenRefreshMinutes());
                String reason = overdue ? overdueCancelReason(c) : cancelReasonOf(id);
                Act a = actor.cancel(fromDoc.token(), id, reason);
                if (!a.ok() && expired(a)) {
                    fromDoc = pool.reloginOrSelf(fromDoc, 0);
                    a = actor.cancel(fromDoc.token(), id, reason);
                }
                processed++;
                record(a, patientName, id, (overdue ? "转出科室撤销超时转科 " : "转出科室取消转科 ")
                        + transferNo + "：" + n.path("fromDeptName").asText("") + "→"
                        + n.path("toDeptName").asText(""));
                if (a.ok()) {
                    cancelled++;
                    bump("cancelled");
                } else {
                    failed++;
                    markCool(coolKey);
                }
                continue;
            }

            // 真人耗时：发起后转入科室不会立刻看到并接收
            int dwell = dwellMinutes(c.getAcceptDwellMinutes(), id, "accept");
            if (applyAt != null && now.isBefore(applyAt.plusMinutes(dwell))) {
                continue;
            }

            // 接收是转入科室的事：必须用转入科室医师自己的会话，HIS 按科室范围校验
            RoleSession toDoc = pool.loginDoctorForDept(toDeptId);
            if (toDoc == null) {
                log.debug("转入科室 {} 无医师账号，转科单 {} 本轮无法接收（超时后由转出科室撤销）",
                        toDeptId, transferNo);
                continue;
            }
            toDoc = pool.reloginOrSelf(toDoc, c.getTokenRefreshMinutes());
            String remark = acceptRemarkOf(id);
            Act a = actor.accept(toDoc.token(), id, remark);
            if (!a.ok() && expired(a)) {
                toDoc = pool.reloginOrSelf(toDoc, 0);
                a = actor.accept(toDoc.token(), id, remark);
            }
            processed++;
            record(a, patientName, id, "转入科室接收 " + transferNo + "（" + n.path("fromDeptName").asText("")
                    + "→" + n.path("toDeptName").asText("") + "，床位 " + n.path("toBedNo").asText("") + "）");
            if (a.ok()) {
                accepted++;
                bump("accepted");
            } else {
                failed++;
                markCool(coolKey);
            }
        }
        return new int[]{accepted, cancelled, failed};
    }

    // ── ② 按日配额补发起新转科 ─────────────────────────────────

    /** @return {发起成功数, 失败数} */
    private int[] createNew(RolePool pool, Scan scan, Set<Long> pendingAdmissions,
                            List<Map<String, Object>> actions) {
        BizSimProperties.Transfer c = cfg();
        int applied = 0;
        int failed = 0;
        int quota = Math.max(0, c.getMaxPerDay() - todayCount.getOrDefault("applied", 0));
        int budget = Math.min(Math.max(1, c.getMaxNewPerRound()), quota);
        if (budget <= 0) {
            return new int[]{0, 0};
        }

        List<JsonNode> wards = loadWards(pool);
        if (wards.isEmpty()) {
            return new int[]{0, 0};
        }
        LocalDateTime now = LocalDateTime.now();

        // 候选科室：池里医生的科室打乱顺序，本轮最多探 maxDeptProbePerRound 个，每科拉一遍在院名单
        Set<Long> deptSet = new LinkedHashSet<>();
        for (RoleSession d : pool.allDoctors()) {
            if (d.deptId() > 0) {
                deptSet.add(d.deptId());
            }
        }
        List<Long> depts = new ArrayList<>(deptSet);
        Collections.shuffle(depts);

        int probes = 0;
        int attempts = 0;
        outer:
        for (Long deptId : depts) {
            if (attempts >= budget || probes >= Math.max(1, c.getMaxDeptProbePerRound())) {
                break;
            }
            RoleSession fromDoc = pool.loginDoctorForDept(deptId);
            if (fromDoc == null) {
                continue;
            }
            fromDoc = pool.reloginOrSelf(fromDoc, c.getTokenRefreshMinutes());
            probes++;
            List<JsonNode> admissions = listInHospital(pool, deptId);
            Collections.shuffle(admissions);
            for (JsonNode adm : admissions) {
                if (attempts >= budget) {
                    break outer;
                }
                long admissionId = TransferActor.longOf(adm, "admissionId");
                if (admissionId <= 0) {
                    continue;
                }
                if (TransferActor.longOf(adm, "deptId") != deptId) {
                    continue;
                }
                if (pendingAdmissions.contains(admissionId)) {
                    continue;
                }
                if (Objects.equals(lastApplyDate.get(admissionId), LocalDate.now())) {
                    continue;
                }
                String applyCool = "TRANSFER_APPLY@" + admissionId;
                if (cooled(applyCool)) {
                    continue;
                }
                LocalDateTime admitAt = timeOf(adm, "admitTime");
                if (admitAt != null && now.isBefore(admitAt.plusMinutes(Math.max(0, c.getMinStayMinutes())))) {
                    continue;
                }
                int age = adm.path("age").asInt(-1);
                if (age < 0) {
                    age = 45;
                }
                int gender = adm.path("gender").asInt(0);
                if (gender != 1 && gender != 2) {
                    gender = 0;
                }
                Plan plan = planFor(pool, wards, adm, deptId, age, gender);
                if (plan == null) {
                    continue;
                }
                attempts++;

                fromDoc = pool.reloginOrSelf(fromDoc, c.getTokenRefreshMinutes());
                Act a = actor.save(fromDoc.token(), admissionId, plan.toDeptId(), plan.toWardId(),
                        plan.toBedId(), plan.type(), plan.reason());
                if (!a.ok() && expired(a)) {
                    fromDoc = pool.reloginOrSelf(fromDoc, 0);
                    a = actor.save(fromDoc.token(), admissionId, plan.toDeptId(), plan.toWardId(),
                            plan.toBedId(), plan.type(), plan.reason());
                }
                String no = a.ok() ? a.data().asText("") : "";
                record(a, adm.path("patientName").asText(""), admissionId,
                        "转出科室发起转科 " + no + "（" + adm.path("deptName").asText("") + "→"
                                + plan.toDeptName() + " " + plan.toBedNo() + "，" + typeText(plan.type()) + "）");
                if (a.ok()) {
                    applied++;
                    bump("applied");
                    lastApplyDate.put(admissionId, LocalDate.now());
                    pendingAdmissions.add(admissionId);
                    continue;
                }
                failed++;
                markCool(applyCool);
                // 这一张没发成（床位被占/校验拒绝），换下一位候选
                pendingAdmissions.remove(admissionId);
            }
        }
        return new int[]{applied, failed};
    }

    private List<JsonNode> listInHospital(RolePool pool, long deptId) {
        BizSimProperties.Transfer c = cfg();
        RoleSession doc = pool.loginDoctorForDept(deptId);
        if (doc == null) {
            return List.of();
        }
        doc = pool.reloginOrSelf(doc, c.getTokenRefreshMinutes());
        CallResult r = actor.inHospital(doc.token(), 1, ADMIT_PAGE_SIZE);
        if (r.bizCode() == 200) {
            return TransferActor.records(r.data());
        }
        if (expired(r)) {
            RoleSession fresh = pool.reloginOrSelf(doc, 0);
            CallResult again = actor.inHospital(fresh.token(), 1, ADMIT_PAGE_SIZE);
            if (again.bizCode() == 200) {
                return TransferActor.records(again.data());
            }
        }
        return List.of();
    }

    private List<JsonNode> loadWards(RolePool pool) {
        RoleSession any = pool.one("doctor");
        if (any == null) {
            return List.of();
        }
        any = pool.reloginOrSelf(any, cfg().getTokenRefreshMinutes());
        CallResult r = actor.wards(any.token());
        if (r.bizCode() != 200) {
            return List.of();
        }
        JsonNode data = r.data();
        List<JsonNode> out = new ArrayList<>();
        if (data.isArray()) {
            data.forEach(out::add);
        } else if (data.path("records").isArray()) {
            data.path("records").forEach(out::add);
        }
        return out;
    }

    /** 一位患者的转科方案：转入科室/病区/空床/类型/转科理由。 */
    private record Plan(long toDeptId, String toDeptName, long toWardId, String toWardName,
                        long toBedId, String toBedNo, int type, String reason) {
    }

    private Plan planFor(RolePool pool, List<JsonNode> wards, JsonNode adm, long fromDeptId,
                         int age, int gender) {
        BizSimProperties.Transfer c = cfg();
        String fromDeptName = adm.path("deptName").asText("");
        boolean fromIcu = isIcu(fromDeptName);
        int ageDays = age * 365;

        // 意愿：ICU 患者转回普通病区（类型 4）；普通患者里少量转入 ICU（类型 3，有床才成）
        int roll = ThreadLocalRandom.current().nextInt(100);
        boolean toIcu = !fromIcu && roll < (int) Math.round(c.getIcuInRatio() * 100);
        String fromGroup = groupOf(fromDeptName);

        List<JsonNode> cands = new ArrayList<>();
        for (JsonNode w : wards) {
            long wDeptId = TransferActor.longOf(w, "deptId");
            if (wDeptId <= 0 || wDeptId == fromDeptId) {
                continue;
            }
            if (w.path("freeBeds").asInt(0) <= 0) {
                continue;
            }
            String dn = w.path("deptName").asText("");
            boolean wIcu = isIcu(dn);
            if (toIcu) {
                if (!wIcu) {
                    continue;
                }
            } else if (wIcu) {
                continue;
            } else if (!fromIcu && !fromGroup.equals(groupOf(dn))) {
                continue;
            }
            if (!WardPicker.fits(dn, age, ageDays, gender)) {
                continue;
            }
            cands.add(w);
        }
        // 同类科室都没床时退一步：只要收得下这个患者就行（ICU 出入仍按原口径）
        if (cands.isEmpty() && !toIcu && !fromIcu) {
            for (JsonNode w : wards) {
                long wDeptId = TransferActor.longOf(w, "deptId");
                if (wDeptId <= 0 || wDeptId == fromDeptId) {
                    continue;
                }
                if (w.path("freeBeds").asInt(0) <= 0) {
                    continue;
                }
                String dn = w.path("deptName").asText("");
                if (isIcu(dn) || !WardPicker.fits(dn, age, ageDays, gender)) {
                    continue;
                }
                cands.add(w);
            }
        }
        if (cands.isEmpty()) {
            return null;
        }

        // 转入科室必须有医师账号才接得了单；没有的就换下一个病区
        while (!cands.isEmpty()) {
            JsonNode ward = WardPicker.pickFitting(cands, age, ageDays, gender);
            if (ward == null) {
                return null;
            }
            long toDeptId = TransferActor.longOf(ward, "deptId");
            String dn = ward.path("deptName").asText("");
            if (pool.loginDoctorForDept(toDeptId) == null) {
                cands.remove(ward);
                continue;
            }
            long toWardId = TransferActor.longOf(ward, "wardId");
            JsonNode bed = pickFreeBed(pool, toWardId);
            if (bed == null) {
                cands.remove(ward);
                continue;
            }
            int type;
            if (fromIcu) {
                type = TransferActor.TYPE_FROM_ICU;
            } else if (toIcu) {
                type = TransferActor.TYPE_TO_ICU;
            } else if (fromDeptName.contains("急诊")) {
                type = TransferActor.TYPE_EMERGENCY;
            } else {
                type = TransferActor.TYPE_NORMAL;
            }
            return new Plan(toDeptId, dn, toWardId, ward.path("wardName").asText(""),
                    TransferActor.longOf(bed, "bedId"), bed.path("bedNo").asText(""),
                    type, reasonFor(fromDeptName, dn, type));
        }
        return null;
    }

    private JsonNode pickFreeBed(RolePool pool, long wardId) {
        RoleSession any = pool.one("doctor");
        if (any == null) {
            return null;
        }
        any = pool.reloginOrSelf(any, cfg().getTokenRefreshMinutes());
        CallResult r = actor.freeBeds(any.token(), wardId);
        if (r.bizCode() != 200) {
            return null;
        }
        List<JsonNode> free = new ArrayList<>();
        JsonNode data = r.data();
        if (data.isArray()) {
            data.forEach(n -> {
                if (n.path("bedStatus").asInt(0) == TransferActor.BED_FREE && TransferActor.longOf(n, "bedId") > 0) {
                    free.add(n);
                }
            });
        }
        return free.isEmpty() ? null : free.get(ThreadLocalRandom.current().nextInt(free.size()));
    }

    // ── 转科业务文案：理由 / 撤销原因 / 接收备注 ────────────────

    private String reasonFor(String fromDeptName, String toDeptName, int type) {
        if (type == TransferActor.TYPE_TO_ICU) {
            return "患者病情危重，出现意识及呼吸循环不稳定，经评估需转入重症医学科监护治疗";
        }
        if (type == TransferActor.TYPE_FROM_ICU) {
            return "患者病情较前好转，生命体征平稳，转出重症医学科至" + toDeptName + "继续专科治疗";
        }
        if (type == TransferActor.TYPE_EMERGENCY) {
            return "急诊留观期间病情变化，经会诊评估需转入" + toDeptName + "进一步诊治";
        }
        String to = toDeptName == null ? "" : toDeptName;
        if (to.contains("心血管内科")) {
            return "患者反复胸闷、心悸，心电图及心肌酶提示异常，转入心血管内科进一步诊治";
        }
        if (to.contains("神经内科")) {
            return "患者突发头晕伴肢体麻木，头颅影像提示缺血性改变，转入神经内科进一步诊治";
        }
        if (to.contains("呼吸内科")) {
            return "患者咳嗽咳痰伴发热，胸部 CT 提示肺部感染，转入呼吸内科进一步诊治";
        }
        if (to.contains("消化内科")) {
            return "患者腹痛腹胀伴消化道症状，需转入消化内科进一步检查治疗";
        }
        if (to.contains("肾内科")) {
            return "患者肾功能进行性异常，需转入肾内科进一步诊治";
        }
        if (to.contains("内分泌")) {
            return "患者血糖控制不佳，需转入内分泌科调整降糖方案";
        }
        if (to.contains("血液内科")) {
            return "患者血常规提示三系减少，需转入血液内科进一步检查明确病因";
        }
        if (to.contains("肿瘤")) {
            return "患者明确肿瘤诊断，转入" + to + "行专科抗肿瘤治疗";
        }
        if (to.contains("外科") || to.contains("骨科")) {
            return "患者住院期间出现外科情况，经外科会诊评估需转入" + to + "进一步手术治疗";
        }
        if (to.contains("妇科") || to.contains("产科") || to.contains("生殖") || to.contains("产前")) {
            return "患者因妇科及生育相关情况，需转入" + to + "进一步诊治";
        }
        if (to.contains("小儿") || to.contains("新生儿") || to.contains("儿童")) {
            return "患儿病情需要，转入" + to + "进一步诊治";
        }
        if (to.contains("中医") || to.contains("针灸")) {
            return "患者病情稳定，为求中医康复治疗转入" + to + "继续诊治";
        }
        return "患者住院期间病情变化，经会诊评估需转入" + to + "进一步诊治";
    }

    private String cancelReasonOf(long id) {
        String[] reasons = {
                "患者家属要求暂缓转科，继续原科室治疗",
                "转入科室床位周转紧张，重新安排转科时间",
                "复查后病情较前稳定，暂不需要转科"
        };
        return reasons[(int) Math.floorMod(id * 7 + 3, reasons.length)];
    }

    private String overdueCancelReason(BizSimProperties.Transfer c) {
        return "待接收超过 " + c.getOverdueCancelMinutes() + " 分钟未安排，转出科室撤销申请并重新评估";
    }

    private String acceptRemarkOf(long id) {
        String[] remarks = {
                "已核对患者信息及转入床位，转入我科继续治疗",
                "已与转出科室完成交接，转入我科继续治疗"
        };
        return remarks[(int) Math.floorMod(id * 13 + 5, remarks.length)];
    }

    private static String typeText(int type) {
        return switch (type) {
            case TransferActor.TYPE_EMERGENCY -> "急诊转科";
            case TransferActor.TYPE_TO_ICU -> "转入ICU";
            case TransferActor.TYPE_FROM_ICU -> "ICU转出";
            default -> "普通转科";
        };
    }

    /** 科室大类：普通转科只在同类科室之间发生（内科转内科、外科转外科）。 */
    private static String groupOf(String deptName) {
        String n = deptName == null ? "" : deptName;
        if (isIcu(n)) {
            return "ICU";
        }
        if (n.contains("急诊")) {
            return "急诊";
        }
        if (n.contains("小儿") || n.contains("新生儿") || n.contains("儿童")) {
            return "儿科";
        }
        if (n.contains("妇科") || n.contains("产科") || n.contains("生殖") || n.contains("产前")) {
            return "妇产";
        }
        if (n.contains("外科") || n.contains("骨科") || n.contains("烧伤") || n.contains("整形")) {
            return "外科";
        }
        if (n.contains("中医") || n.contains("针灸")) {
            return "中医";
        }
        if (n.contains("内科") || n.contains("病科") || n.contains("全科") || n.contains("内分泌")
                || n.contains("风湿") || n.contains("肿瘤") || n.contains("安宁") || n.contains("肝病")) {
            return "内科";
        }
        return "其他";
    }

    private static boolean isIcu(String deptName) {
        String n = deptName == null ? "" : deptName;
        return n.contains("重症") || n.contains("ICU");
    }

    // ── 看板 / 状态 ─────────────────────────────────────────

    /** 只读运行态：给观察台/联调查看，不做任何写操作。 */
    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        BizSimProperties.Transfer c = cfg();
        m.put("enabled", c.isEnabled());
        m.put("auto", c.isAuto());
        Map<String, Object> conf = new LinkedHashMap<>();
        conf.put("tickMinutes", c.getTickMinutes());
        conf.put("maxPerDay", c.getMaxPerDay());
        conf.put("maxNewPerRound", c.getMaxNewPerRound());
        conf.put("maxAcceptPerRound", c.getMaxAcceptPerRound());
        conf.put("minStayMinutes", c.getMinStayMinutes());
        conf.put("acceptDwellMinutes", c.getAcceptDwellMinutes());
        conf.put("cancelRatio", c.getCancelRatio());
        conf.put("overdueCancelMinutes", c.getOverdueCancelMinutes());
        conf.put("icuInRatio", c.getIcuInRatio());
        m.put("config", conf);
        m.put("round", roundNo);
        m.put("lastRoundAt", lastRoundAt == null ? null : lastRoundAt.format(TS));
        m.put("lastNote", lastNote);
        m.put("today", snapshotToday());
        List<Map<String, Object>> recentCopy;
        synchronized (recent) {
            recentCopy = new ArrayList<>(recent);
        }
        m.put("recent", recentCopy);
        return m;
    }

    private Map<String, Object> snapshotToday() {
        synchronized (todayCount) {
            return new LinkedHashMap<>(todayCount);
        }
    }

    // ── 小工具 ──────────────────────────────────────────────

    private RolePool ensurePool() {
        RolePool pool = journey.pool();
        if (pool == null || pool.snapshot().isEmpty()) {
            try {
                journey.init(false);
            } catch (Exception e) {
                log.debug("岗位池初始化失败：{}", e.getMessage());
            }
            pool = journey.pool();
        }
        return pool;
    }

    private void resetDailyCounters() {
        LocalDate today = LocalDate.now();
        if (!today.equals(counterDate)) {
            counterDate = today;
            synchronized (todayCount) {
                todayCount.clear();
            }
            lastApplyDate.entrySet().removeIf(e -> !today.equals(e.getValue()));
            cooldown.clear();
        }
    }

    private void bump(String key) {
        synchronized (todayCount) {
            todayCount.merge(key, 1, Integer::sum);
        }
    }

    private void record(Act a, String patient, long refId, String summary) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("at", LocalDateTime.now().format(TS));
        row.put("step", a.step());
        row.put("ok", a.ok());
        row.put("ms", a.ms());
        row.put("summary", summary);
        row.put("patient", patient == null ? "" : patient);
        row.put("refId", refId);
        if (!a.ok()) {
            row.put("error", "HTTP " + a.httpStatus() + " / " + a.bizCode() + " " + a.message());
            bump("fails");
            log.warn("转科{}失败（{}）：{}", a.step(), refId, summary);
        }
        synchronized (recent) {
            recent.addFirst(row);
            while (recent.size() > 40) {
                recent.removeLast();
            }
        }
    }

    private boolean cooled(String key) {
        LocalDateTime until = cooldown.get(key);
        if (until == null) {
            return false;
        }
        if (LocalDateTime.now().isAfter(until)) {
            cooldown.remove(key);
            return false;
        }
        return true;
    }

    private void markCool(String key) {
        cooldown.put(key, LocalDateTime.now().plusMinutes(Math.max(1, cfg().getCooldownMinutes())));
    }

    private static boolean expired(CallResult r) {
        return r != null && (r.httpStatus() == 401 || r.bizCode() == 401);
    }

    private static boolean expired(Act a) {
        return a != null && ((a.httpStatus() != null && a.httpStatus() == 401)
                || (a.bizCode() != null && a.bizCode() == 401));
    }

    /** 按单据 id 取定值的「人工耗时」（分钟，区间内）：同一张单重启前后等待时长一致。 */
    private static int dwellMinutes(int[] range, long seed, String salt) {
        int lo = range == null || range.length == 0 ? 0 : Math.max(0, range[0]);
        int hi = range == null || range.length < 2 ? lo : Math.max(lo, range[1]);
        if (hi <= lo) {
            return lo;
        }
        long h = seed * 2654435761L + (salt == null ? 0 : salt.hashCode());
        return lo + (int) Math.floorMod(h, hi - lo + 1);
    }

    private static LocalDateTime timeOf(JsonNode n, String field) {
        String v = n.path(field).asText("").trim();
        if (v.isEmpty() || "null".equals(v)) {
            return null;
        }
        try {
            if (v.length() > 19) {
                v = v.substring(0, 19).replace('T', ' ');
            }
            return LocalDateTime.parse(v, TS);
        } catch (Exception e) {
            return null;
        }
    }
}