package com.cs.simlab.web;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.biz.insurance.MssInsuranceClient;
import com.cs.simlab.biz.journey.CaApprover;
import com.cs.simlab.biz.journey.CertSeeder;
import com.cs.simlab.biz.journey.InpatientWardActor;
import com.cs.simlab.biz.journey.InpatientWardActor.HisState;
import com.cs.simlab.biz.journey.InpatientWardActor.WardContext;
import com.cs.simlab.biz.journey.PathwayPlan;
import com.cs.simlab.biz.journey.RolePool;
import com.cs.simlab.biz.journey.RoleSession;
import com.cs.simlab.biz.journey.WardDayCharge;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.cs.simlab.persist.SimPersistService;
import com.cs.simlab.persist.entity.SimRunInstance;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * 住院在院状态机：跨轮次推进在院仿真患者。
 *
 * <p>每轮巡检做三件事：
 * <ol>
 *   <li>准入：在途数未超上限时新收住院，建档占床后落一条 INPATIENT 实例；</li>
 *   <li>对账：按 admissionId 回读 HIS 住院列表，在院才继续推，已出院直接收尾，查不到累计失联次数；</li>
 *   <li>推进：按实例当前阶段与停留时长，调 {@link InpatientWardActor} 执行下一个阶段动作，回写进度与快照。</li>
 * </ol>
 *
 * <p>状态正本在 HIS：在不在院、医嘱/账单/文书状态都以 HIS 接口回读为准；本服务只保存编排上下文
 * （挂的哪张 admissionId、床位、人设、走到哪个阶段），落在仿真留痕库 hn_simlab，不直连 HIS 库。
 */
@Service
public class InpatientWardService {

    private static final Logger log = LoggerFactory.getLogger(InpatientWardService.class);
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final String BIZ = "INPATIENT";

    private final BizSimProperties props;
    private final JourneyService journey;
    private final SimPersistService persist;
    private final ObjectMapper objectMapper;
    private final JsonHttp http;
    private final MssInsuranceClient insurance;

    private volatile InpatientWardActor actor;

    private final LongAdder admitted = new LongAdder();
    private final LongAdder advanced = new LongAdder();
    private final LongAdder discharged = new LongAdder();
    private final LongAdder failed = new LongAdder();
    private final LongAdder reconciled = new LongAdder();

    /** 最近一轮巡检汇总，看板只读展示。 */
    private volatile Map<String, Object> lastWatch = Map.of();

    /** 当天已补过床日费的住院ID：内存去重，HIS 侧再按 sourceType+sourceId+itemCode 兜一层。 */
    private final Set<String> chargedToday = ConcurrentHashMap.newKeySet();
    private volatile String chargedDay = "";
    private final AtomicInteger chargePageCursor = new AtomicInteger(1);
    /** 最近一轮床日计费汇总。 */
    private volatile Map<String, Object> lastCharge = Map.of();

    public InpatientWardService(BizSimProperties props, JourneyService journey,
                                SimPersistService persist, ObjectMapper objectMapper) {
        this.props = props;
        this.journey = journey;
        this.persist = persist;
        this.objectMapper = objectMapper;
        this.http = new JsonHttp(props.getBaseUrl());
        this.insurance = new MssInsuranceClient(props.getInsurance());
    }

    // ── 巡检主流程 ──────────────────────────────────────────

    public synchronized Map<String, Object> sweep() {
        BizSimProperties.InpatientWard cfg = props.getInpatientWard();
        if (!cfg.isEnabled()) {
            return Map.of("skipped", "住院状态机未启用（inpatient-ward.enabled=false）");
        }
        RolePool pool = ensureActor();
        if (pool == null) {
            Map<String, Object> skip = Map.of("skipped", "岗位池未就绪");
            lastWatch = skip;
            return skip;
        }

        List<SimRunInstance> running = persist == null ? List.of() : persist.listRunning(BIZ);
        List<Map<String, Object>> actions = new ArrayList<>();

        // 1. 准入新收：在途未超上限，本轮按配额收人。
        int admitBudget = Math.max(0, cfg.getNewAdmitPerRound());
        if (running.size() < cfg.getMaxInWard()) {
            for (int i = 0; i < admitBudget && running.size() + i < cfg.getMaxInWard(); i++) {
                InpatientWardActor.AdmitOutcome outcome = actor.admitNew();
                if (!outcome.ok()) {
                    failed.increment();
                    actions.add(action("入院", "", "", false, outcome.failReason(), null, null));
                    log.debug("住院新收未成功：{}", outcome.failReason());
                    break;
                }
                WardContext ctx = outcome.ctx();
                Long instanceId = persistContext(ctx, InpatientWardActor.STAGE_ADMITTED, "待开立医嘱");
                if (instanceId != null) {
                    SimRunInstance created = persist.getInstance(instanceId);
                    if (created != null) {
                        running.add(created);
                    }
                    admitted.increment();
                }
                actions.add(action("入院", ctx.patientName, ctx.bedNo, true,
                        "新收住院，床位 " + ctx.bedNo, null, null));
            }
        }

        // 2. 遍历在途实例：对账 → 推进。
        for (SimRunInstance inst : running) {
            WardContext ctx = parseCtx(inst.getDetailJson());
            if (ctx == null || ctx.admissionId <= 0) {
                continue;
            }
            try {
                advanceOne(inst, ctx, cfg, actions);
            } catch (Exception e) {
                failed.increment();
                log.warn("住院实例 {} 推进异常：{}", inst.getId(), e.getMessage());
                actions.add(action(inst.getStage(), ctx.patientName, ctx.bedNo, false,
                        "推进异常：" + e.getMessage(), null, null));
            }
        }

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("inWard", running.size());
        m.put("admitted", admitted.sum());
        m.put("advanced", advanced.sum());
        m.put("discharged", discharged.sum());
        m.put("failed", failed.sum());
        m.put("reconciled", reconciled.sum());
        m.put("actions", actions);
        lastWatch = m;
        return m;
    }

    /**
     * 在院患者当日床日费用批量计费（真账里的「每日摆药/计费」动作）。
     *
     * <p>住院收入在真账上是每天滚出来的：床位费、护理费、诊查费一天一条，药品按续方，
     * 检验影像按频次。仿真只靠医嘱执行那条线，历史在院患者一天只有几笔账，
     * 算下来住院床日费用只有三甲的三分之一不到。这里按在院列表轮转补当天费用，
     * 单日只给同一住院补一次，HIS 侧再按 sourceType+sourceId+itemCode 幂等判重。
     *
     * @param limit 本轮最多给几位患者补账；在院列表按 200/页轮转翻页
     */
    public synchronized Map<String, Object> chargeDaily(int limit) {
        BizSimProperties.InpatientWard cfg = props.getInpatientWard();
        if (!cfg.isEnabled() || !cfg.isDailyChargeEnabled()) {
            return Map.of("skipped", "床日批量计费未启用");
        }
        RolePool pool = ensureActor();
        if (pool == null) {
            return Map.of("skipped", "岗位池未就绪");
        }
        RoleSession cashier = pool.one("cashier");
        RoleSession reader = pool.one("admin");
        if (reader == null) {
            reader = cashier;
        }
        if (cashier == null || reader == null) {
            return Map.of("skipped", "缺收费员/管理员岗位");
        }
        String today = LocalDate.now().toString();
        if (!today.equals(chargedDay)) {
            chargedToday.clear();
            chargedDay = today;
            chargePageCursor.set(1);
        }

        int budget = Math.max(1, limit);
        int pages = Math.max(1, cfg.getDailyChargePages());
        LocalDate todayDate = LocalDate.now();
        int patients = 0;
        int rows = 0;
        int failed = 0;
        int pathEnrolled = 0;
        List<String> errors = new ArrayList<>();
        for (int i = 0; i < pages && patients < budget; i++) {
            int pageNum = (chargePageCursor.get() - 1 + i) % pages + 1;
            CallResult r = http.get("/patient/inpatient/listPage?admitStatus=1&pageNum=" + pageNum
                    + "&pageSize=200", reader.token());
            if (r.bizCode() != 200) {
                errors.add("在院列表第" + pageNum + "页读取失败：" + r.message());
                continue;
            }
            for (JsonNode n : r.data().path("records")) {
                if (patients >= budget) {
                    break;
                }
                long admissionId = n.path("admissionId").asLong(0);
                long patientId = n.path("patientId").asLong(0);
                if (admissionId <= 0 || patientId <= 0) {
                    continue;
                }
                String key = String.valueOf(admissionId);
                if (chargedToday.contains(key)) {
                    continue;
                }
                try {
                String admitText = n.path("admitTime").asText("");
                LocalDate admitDate;
                try {
                    admitDate = admitText.length() >= 10
                            ? LocalDate.parse(admitText.substring(0, 10)) : todayDate;
                } catch (Exception e) {
                    admitDate = todayDate;
                }
                if (admitDate.isAfter(todayDate)) {
                    admitDate = todayDate;
                }
                long deptId = n.path("deptId").asLong(0);
                String deptName = n.path("deptName").asText("");
                String patientNo = n.path("patientNo").asText("");
                String patientName = n.path("patientName").asText("");
                String diagnosisCode = n.path("diagnosisCode").asText("");
                if (diagnosisCode.isBlank()) {
                    diagnosisCode = n.path("admitDiagnosisCode").asText("");
                }
                String diagnosisName = n.path("diagnosis").asText("");
                if (diagnosisName.isBlank()) {
                    diagnosisName = n.path("admitDiagnosisName").asText("");
                }
                // 已生成日清单的日期（按住院号查账，缺失的日期才补）
                CallResult bill = http.get("/charge/inpatient/account/dailyBill?admissionId=" + admissionId
                        + "&beginDate=" + admitDate + "&endDate=" + todayDate, reader.token());
                if (bill.bizCode() != 200) {
                    failed++;
                    log.warn("住院 {} 日清单回读失败：code={} msg={}", admissionId, bill.bizCode(), bill.message());
                    if (errors.size() < 3) {
                        errors.add("住院 " + admissionId + " 日清单回读失败：" + bill.message());
                    }
                    continue;
                }
                Set<String> covered = new java.util.HashSet<>();
                for (JsonNode d : bill.data().path("days")) {
                    String ds = d.path("date").asText("");
                    if (ds.length() >= 10) {
                        covered.add(ds.substring(0, 10));
                    }
                }
                List<LocalDate> missing = new ArrayList<>();
                for (LocalDate d = admitDate; !d.isAfter(todayDate); d = d.plusDays(1)) {
                    if (!covered.contains(d.toString())) {
                        missing.add(d);
                    }
                }
                // 按入院诊断入临床路径（已入径回读；匹配不到走通用床日包）
                RoleSession doctor = pool.loginDoctorForDept(deptId);
                if (doctor == null) {
                    doctor = pool.one("doctor");
                }
                PathwayPlan.Plan plan = PathwayPlan.resolve(http, doctor, admissionId, deptId,
                        diagnosisCode, diagnosisName, admitDate);
                if (plan != null) {
                    pathEnrolled++;
                }
                if (missing.isEmpty()) {
                    // 当日已有费用（如入院当日医嘱执行费）：不断言缺日，但已按路径入径
                    chargedToday.add(key);
                    continue;
                }
                patients++;
                boolean allOk = true;
                int gotTotal = 0;
                for (LocalDate date : missing) {
                    int got = PathwayPlan.chargeDay(http, cashier, admissionId, patientId, patientNo,
                            patientName, deptId, deptName, admitDate, date, plan,
                            "在院患者日清单（仿真按临床路径每日计费）");
                    gotTotal += got;
                    if (got <= 0) {
                        allOk = false;
                    }
                }
                rows += gotTotal;
                if (allOk) {
                    chargedToday.add(key);
                } else {
                    failed++;
                    if (errors.size() < 3) {
                        errors.add("住院 " + admissionId + " 补日清单失败（" + admitDate + "~" + todayDate + " 缺 "
                                + missing.size() + " 天，成功 " + gotTotal + " 笔）");
                    }
                }
                } catch (Exception e) {
                    failed++;
                    log.warn("住院 {} 入径/补日清单异常：{}", admissionId, e.toString());
                }
            }
            chargePageCursor.set(pageNum % pages + 1);
        }

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("patients", patients);
        m.put("rows", rows);
        m.put("failed", failed);
        m.put("pathwayEnrolled", pathEnrolled);
        m.put("errors", errors);
        lastCharge = m;
        log.info("床日批量计费：本轮补日清单 {} 人 / {} 行，路径入径 {} 人，失败 {} 人",
                patients, rows, pathEnrolled, failed);
        return m;
    }

    /** 最近一轮床日计费汇总（看板只读）。 */
    public Map<String, Object> lastCharge() {
        return lastCharge;
    }

    /** 单个在途实例：先对账 HIS，再按阶段推进。 */
    private void advanceOne(SimRunInstance inst, WardContext ctx,
                            BizSimProperties.InpatientWard cfg, List<Map<String, Object>> actions) {
        HisState state = actor.fetchHisState(ctx);
        switch (state) {
            case DISCHARGED -> {
                // HIS 已出院：仿真实例对账收尾，不再重复办出院。
                persist.finishInstance(inst.getId(), "SUCCESS", InpatientWardActor.STAGE_DISCHARGED,
                        "HIS 侧已出院，仿真实例对账收尾", null, ctxJson(ctx));
                reconciled.increment();
                discharged.increment();
                bumpDaily(true);
                actions.add(action(inst.getStage(), ctx.patientName, ctx.bedNo, true,
                        "对账：HIS 已出院，实例收尾", null, null));
                return;
            }
            case NOT_FOUND -> {
                ctx.failStreak++;
                persist.updateProgress(inst.getId(), inst.getStage(), "回读 HIS 未查到住院单", ctxJson(ctx));
                if (ctx.failStreak >= cfg.getMaxNotFoundRounds()) {
                    persist.reconcileStatus(inst.getId(), "ABORTED", inst.getStage(),
                            "连续 " + ctx.failStreak + " 轮回读 HIS 查无此住院单，兜底收尾");
                    failed.increment();
                    actions.add(action(inst.getStage(), ctx.patientName, ctx.bedNo, false,
                            "对账失联，兜底收尾（" + ctx.failStreak + " 轮未查到）", null, null));
                } else {
                    actions.add(action(inst.getStage(), ctx.patientName, ctx.bedNo, false,
                            "回读 HIS 未查到住院单（第 " + ctx.failStreak + " 次）", null, null));
                }
                return;
            }
            case UNKNOWN -> {
                actions.add(action(inst.getStage(), ctx.patientName, ctx.bedNo, false,
                        "HIS 状态回读失败，本轮跳过", null, null));
                return;
            }
            case IN_HOSPITAL -> ctx.failStreak = 0;
        }

        // 失败冷却：冷却期内不重复撞同一个报错。
        LocalDateTime lastAttempt = parseTs(ctx.lastAttemptAt);
        if (lastAttempt != null && ctx.failStreak > 0
                && Duration.between(lastAttempt, LocalDateTime.now()).toMinutes() < cfg.getCooldownMinutes()) {
            actions.add(action(inst.getStage(), ctx.patientName, ctx.bedNo, true,
                    "失败冷却中，本轮跳过", null, null));
            return;
        }

        // 阶段间隔：不到最小间隔本轮停在原阶段。
        LocalDateTime lastStage = parseTs(ctx.lastStageAt);
        if (lastStage != null
                && Duration.between(lastStage, LocalDateTime.now()).toMinutes() < cfg.getMinStageGapMinutes()) {
            actions.add(action(inst.getStage(), ctx.patientName, ctx.bedNo, true,
                    "阶段间隔未到，本轮停留", null, null));
            return;
        }

        advanceByStage(inst, ctx, cfg, actions);
    }

    /** 按当前阶段挑下一个动作；成功推进阶段，失败留痕并计冷却。 */
    private void advanceByStage(SimRunInstance inst, WardContext ctx,
                                BizSimProperties.InpatientWard cfg, List<Map<String, Object>> actions) {
        String stage = inst.getStage();
        InpatientWardActor.StageResult res;
        String nextStage;

        switch (stage == null ? "" : stage) {
            case InpatientWardActor.STAGE_ADMITTED -> {
                res = actor.writeOrders(ctx);
                nextStage = InpatientWardActor.STAGE_ORDER_WRITTEN;
            }
            case InpatientWardActor.STAGE_ORDER_WRITTEN -> {
                res = actor.verifyOrders(ctx);
                nextStage = InpatientWardActor.STAGE_ORDER_VERIFIED;
            }
            case InpatientWardActor.STAGE_ORDER_VERIFIED -> {
                res = actor.assess(ctx);
                nextStage = InpatientWardActor.STAGE_ASSESSED;
            }
            case InpatientWardActor.STAGE_ASSESSED -> {
                res = actor.nursingFirstShift(ctx);
                nextStage = InpatientWardActor.STAGE_NURSING_RECORDED;
            }
            case InpatientWardActor.STAGE_NURSING_RECORDED -> {
                res = actor.execOrders(ctx);
                nextStage = InpatientWardActor.STAGE_ORDERS_EXECUTED;
            }
            case InpatientWardActor.STAGE_ORDERS_EXECUTED -> {
                res = actor.bill(ctx);
                nextStage = InpatientWardActor.STAGE_BILLED;
            }
            case InpatientWardActor.STAGE_BILLED -> {
                res = dischargeOrRound(inst, ctx, cfg, actions);
                nextStage = InpatientWardActor.STAGE_BILLED;
            }
            default -> {
                actions.add(action(stage, ctx.patientName, ctx.bedNo, false, "未知阶段，跳过", null, null));
                return;
            }
        }

        if (res == null) {
            return;
        }
        ctx.lastAttemptAt = LocalDateTime.now().format(TS);

        if (!res.ok()) {
            ctx.failStreak++;
            persist.addStep(inst.getId(), new SimPersistService.StepRecord(
                    res.stage(), null, null, res.httpStatus(), res.bizCode(), false, res.ms(), res.message()));
            persist.updateProgress(inst.getId(), stage, res.message(), ctxJson(ctx));
            failed.increment();
            actions.add(action(stage, ctx.patientName, ctx.bedNo, false, res.message(),
                    res.bizCode(), res.httpStatus()));
            return;
        }

        if (InpatientWardActor.STAGE_DISCHARGED.equals(res.stage())) {
            // 出院是终态：收尾实例并计当日聚合。
            persist.addStep(inst.getId(), new SimPersistService.StepRecord(
                    res.stage(), null, null, res.httpStatus(), res.bizCode(), true, res.ms(), res.message()));
            persist.finishInstance(inst.getId(), "SUCCESS", InpatientWardActor.STAGE_DISCHARGED,
                    null, null, ctxJson(ctx));
            discharged.increment();
            bumpDaily(true);
            actions.add(action(res.stage(), ctx.patientName, ctx.bedNo, true, res.message(),
                    res.bizCode(), res.httpStatus()));
            return;
        }

        // 巡视补文书不算阶段跃迁：仍停在 BILLED，只更新轮次与快照。
        if (InpatientWardActor.STAGE_BILLED.equals(res.stage()) && !res.skipped()
                && ctx.roundIndex < 3) {
            ctx.roundIndex++;
        }
        String target = res.skipped() ? nextStage : res.stage();
        ctx.lastStageAt = LocalDateTime.now().format(TS);
        persist.addStep(inst.getId(), new SimPersistService.StepRecord(
                res.stage(), null, null, res.httpStatus(), res.bizCode(), true, res.ms(), res.message()));
        persist.updateProgress(inst.getId(), target, nextActionOf(target), ctxJson(ctx));
        advanced.increment();
        actions.add(action(target, ctx.patientName, ctx.bedNo, true, res.message(),
                res.bizCode(), res.httpStatus()));
    }

    /**
     * BILLED 阶段：满住院时长就结算出院，否则补一批巡视文书。
     *
     * <p>注意：这里的时长只是仿真「什么时候去点出院」的节奏触发器，不是出院门禁。
     * 能不能出院由 HIS 出院接口校验（未结算拦截、重复出院拦截、死亡一致性等都在 HIS）；
     * 被 HIS 拒了就记失败冷却，不在仿真侧强行放行。
     */
    private InpatientWardActor.StageResult dischargeOrRound(SimRunInstance inst, WardContext ctx,
                                                            BizSimProperties.InpatientWard cfg,
                                                            List<Map<String, Object>> actions) {
        LocalDateTime admitAt = ctx.admitAt();
        long hours = admitAt == null ? Long.MAX_VALUE
                : Duration.between(admitAt, LocalDateTime.now()).toHours();
        if (hours >= cfg.getDischargeAfterHours()) {
            return actor.settleAndDischarge(ctx);
        }
        if (ctx.roundIndex >= 3) {
            return InpatientWardActor.StageResult.skip(InpatientWardActor.STAGE_BILLED,
                    "巡视文书已补齐，等待住院时长达标出院（已住 " + hours + " 小时）");
        }
        return actor.nursingRound(ctx, InpatientWardActor.STAGE_BILLED, ctx.roundIndex);
    }

    // ── 留痕与看板 ──────────────────────────────────────────

    private Long persistContext(WardContext ctx, String stage, String nextAction) {
        if (persist == null) {
            return null;
        }
        try {
            String idem = BIZ + ":" + ctx.patientId + ":" + ctx.admissionId;
            return persist.startInstance(new SimPersistService.InstanceCreate(
                    BIZ, ctx.patientName, ctx.patientId, ctx.patientName,
                    ctx.deptId, ctx.wardName, ctx.doctorName, String.valueOf(ctx.admissionId),
                    stage, nextAction, idem, ctxJson(ctx)));
        } catch (Exception e) {
            log.warn("[simlab-persist] 住院实例落库失败: {}", e.getMessage());
            return null;
        }
    }

    private void bumpDaily(boolean ok) {
        if (persist == null) {
            return;
        }
        persist.bumpDaily(BIZ, "total", 1, null);
        persist.bumpDaily(BIZ, ok ? "ok" : "bizError", 1, null);
    }

    /** 看板状态：在院仿真患者列表 + 本轮汇总。 */
    public Map<String, Object> statusMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", props.getInpatientWard().isEnabled());
        m.put("config", Map.of(
                "maxInWard", props.getInpatientWard().getMaxInWard(),
                "dischargeAfterHours", props.getInpatientWard().getDischargeAfterHours(),
                "watchMinutes", props.getInpatientWard().getWatchMinutes()));
        m.put("watch", lastWatch);

        List<Map<String, Object>> patients = new ArrayList<>();
        if (persist != null) {
            for (SimRunInstance inst : persist.listRunning(BIZ)) {
                WardContext ctx = parseCtx(inst.getDetailJson());
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("instanceId", inst.getId());
                row.put("patientName", inst.getPatientName());
                row.put("bedNo", ctx == null ? "" : ctx.bedNo);
                row.put("wardName", ctx == null ? inst.getDeptName() : ctx.wardName);
                row.put("stage", inst.getStage());
                row.put("nextAction", inst.getNextAction());
                row.put("admissionId", ctx == null ? null : ctx.admissionId);
                row.put("admitTime", ctx == null ? inst.getStartTime() : ctx.admitTime);
                if (ctx != null && ctx.admitAt() != null) {
                    row.put("hoursInWard", Duration.between(ctx.admitAt(), LocalDateTime.now()).toHours());
                }
                patients.add(row);
            }
        }
        m.put("patients", patients);
        m.put("inWard", patients.size());
        return m;
    }

    // ── 装配与小工具 ────────────────────────────────────────

    private RolePool ensureActor() {
        if (journey.pool() == null || journey.pool().one("nurse") == null) {
            journey.init(true);
        }
        RolePool pool = journey.pool();
        if (pool == null) {
            return null;
        }
        if (actor == null) {
            BizSimProperties.Journey cfg = props.getJourney();
            CaApprover caApprover = cfg.isCaAutoApprove()
                    ? new CaApprover(cfg.getCaBaseUrl(), cfg.getCaApprovers(), cfg.getCaOperator(),
                            cfg.getCaIssueIntervalMs())
                    : null;
            CertSeeder seeder = new CertSeeder(http, cfg.getSignPin(), caApprover);
            actor = new InpatientWardActor(http, pool, seeder, cfg.getSignPin(), insurance, props);
        }
        return pool;
    }

    private String nextActionOf(String stage) {
        return switch (stage) {
            case InpatientWardActor.STAGE_ORDER_WRITTEN -> "待护士校对医嘱";
            case InpatientWardActor.STAGE_ORDER_VERIFIED -> "待完成入院护理评估";
            case InpatientWardActor.STAGE_ASSESSED -> "待首班护理文书";
            case InpatientWardActor.STAGE_NURSING_RECORDED -> "待执行医嘱并计费";
            case InpatientWardActor.STAGE_ORDERS_EXECUTED -> "待核对住院日清单";
            case InpatientWardActor.STAGE_BILLED -> "在院巡视，等待出院条件";
            default -> "待推进";
        };
    }

    private WardContext parseCtx(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(json, WardContext.class);
        } catch (Exception e) {
            log.debug("住院上下文反序列化失败: {}", e.getMessage());
            return null;
        }
    }

    private String ctxJson(WardContext ctx) {
        try {
            return objectMapper.writeValueAsString(ctx);
        } catch (Exception e) {
            return null;
        }
    }

    private static Map<String, Object> action(String stage, String patient, String bed,
                                               boolean ok, String message, Integer bizCode, Integer httpStatus) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("stage", stage);
        m.put("patientName", patient);
        m.put("bedNo", bed);
        m.put("ok", ok);
        m.put("message", message);
        m.put("bizCode", bizCode);
        m.put("httpStatus", httpStatus);
        return m;
    }

    private static LocalDateTime parseTs(String v) {
        try {
            return v == null || v.isBlank() ? null : LocalDateTime.parse(v, TS);
        } catch (Exception e) {
            return null;
        }
    }
}
