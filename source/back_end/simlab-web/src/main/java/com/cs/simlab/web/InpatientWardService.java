package com.cs.simlab.web;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.biz.insurance.MssInsuranceClient;
import com.cs.simlab.biz.journey.CaApprover;
import com.cs.simlab.biz.journey.CertSeeder;
import com.cs.simlab.biz.journey.DeathChainActor;
import com.cs.simlab.biz.journey.InpatientWardActor;
import com.cs.simlab.biz.journey.InpatientWardActor.HisState;
import com.cs.simlab.biz.journey.InpatientWardActor.WardContext;
import com.cs.simlab.biz.journey.PathwayPlan;
import com.cs.simlab.biz.journey.RolePool;
import com.cs.simlab.biz.journey.RoleSession;
import com.cs.simlab.biz.journey.WardCaseCoding;
import com.cs.simlab.biz.journey.WardDayCharge;
import com.cs.simlab.biz.journey.WardDiagnosis;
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
    /** 死亡后续文书执行器：死亡离院之后接着开证→审核→签发→打印→上报→登记。 */
    private volatile DeathChainActor deathChain;
    /** 住院状态机用的岗位池（死亡链路要按科室找科主任，得从同一池里取）。 */
    private volatile RolePool rolePool;

    // ── 每日死亡名额：真实三甲一天院内死亡个位数，仿真压到 2~3 例，自然日重置 ──
    private final java.util.Random deathRand = new java.util.Random();
    private volatile String deathDay = "";
    private volatile int deathTarget;
    private volatile int deathDone;

    private final LongAdder admitted = new LongAdder();
    private final LongAdder advanced = new LongAdder();
    private final LongAdder discharged = new LongAdder();
    private final LongAdder failed = new LongAdder();
    private final LongAdder reconciled = new LongAdder();

    /** 最近一轮巡检汇总，看板只读展示。 */
    private volatile Map<String, Object> lastWatch = Map.of();

    /** 当天已补过床日费的住院ID：内存去重，HIS 侧再按 sourceType+sourceId+itemCode 兜一层。 */
    private final Set<String> chargedToday = ConcurrentHashMap.newKeySet();
    /**
     * 纳管前明确诊断也没补上的住院（诊断名称在字典查不到、按科室确诊也写不进首页）：不再纳管、不再重试，
     * 等人工明确诊断。按 admissionId 记，进程内有效；重启后最多再撞一次就重新入列。
     */
    private final Set<Long> diagnosisBlocked = ConcurrentHashMap.newKeySet();
    /** 本轮已经补过入院护理评估的纳管患者数（按配置每轮限额，别一轮把 HIS 打满）。 */
    private int assessBackfilledThisSweep = 0;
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
        // 单病区占床上限每轮下发：把病区压在 70%~80%，不靠全局 600 人的帽子把全院塞满
        actor.setWardOccupancyCeiling(cfg.getWardOccupancyCeiling());
        actor.setWardOccupancyTarget(cfg.getWardOccupancyTarget());
        assessBackfilledThisSweep = 0;

        // 0. 纳管：HIS 里在院、但状态机没有在途实例的仿真患者（进程重启遗留/历史存量）——
        //    以 HIS 入院单为准补一个 BILLED 实例并回填计划住院日/出院时刻，之后跟其他人一样按计划出院。
        if (running.size() < cfg.getMaxInWard()) {
            adoptInWard(pool, running, cfg, actions);
        }

        // 1. 准入新收：在途未超上限，本轮按配额收人。
        //    单个病区收不动（没医生/没护士/没空床）不能让整轮停摆——连续失败 5 次才收手。
        int admitBudget = Math.max(0, cfg.getNewAdmitPerRound());
        if (running.size() < cfg.getMaxInWard()) {
            int consecutiveFails = 0;
            for (int i = 0; i < admitBudget && running.size() < cfg.getMaxInWard(); i++) {
                InpatientWardActor.AdmitOutcome outcome = actor.admitNew();
                if (!outcome.ok()) {
                    failed.increment();
                    actions.add(action("入院", "", "", false, outcome.failReason(), null, null));
                    log.debug("住院新收未成功：{}", outcome.failReason());
                    if (++consecutiveFails >= 5) {
                        break;
                    }
                    continue;
                }
                consecutiveFails = 0;
                WardContext ctx = outcome.ctx();
                Long instanceId = persistContext(ctx, InpatientWardActor.STAGE_ADMITTED, "待开立医嘱", false);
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
                // 重症医学科的床日费由 IcuService 按「重症监护/特级护理/监护仪/ICU 床位」出科前整段补记，
                // 这里再按普通病区日清单记一遍就是同一个人两张床位费（实测 12 天 ICU 患者又被计了 3 天三人间）
                if (deptId == props.getIcuWatch().getDeptId()
                        || deptName.contains("重症") || deptName.contains("ICU")) {
                    chargedToday.add(key);
                    continue;
                }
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
        String curStage = inst.getStage() == null ? "" : inst.getStage();
        // 在院患者不是每轮都回读 HIS：没到巡视/预审/出院时点的直接跳过（在院几百人时省掉大把无谓回读）
        if ((InpatientWardActor.STAGE_BILLED.equals(curStage)
                || InpatientWardActor.STAGE_DISCHARGE_READY.equals(curStage))
                && !dueForDischargeWork(curStage, ctx, cfg)) {
            return;
        }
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
                ctx.notFoundStreak++;
                persist.updateProgress(inst.getId(), inst.getStage(), "回读 HIS 未查到住院单", ctxJson(ctx));
                if (ctx.notFoundStreak >= cfg.getMaxNotFoundRounds()) {
                    persist.reconcileStatus(inst.getId(), "ABORTED", inst.getStage(),
                            "连续 " + ctx.notFoundStreak + " 轮回读 HIS 查无此住院单，兜底收尾");
                    failed.increment();
                    actions.add(action(inst.getStage(), ctx.patientName, ctx.bedNo, false,
                            "对账失联，兜底收尾（" + ctx.notFoundStreak + " 轮未查到）", null, null));
                } else {
                    actions.add(action(inst.getStage(), ctx.patientName, ctx.bedNo, false,
                            "回读 HIS 未查到住院单（第 " + ctx.notFoundStreak + " 次）", null, null));
                }
                return;
            }
            case UNKNOWN -> {
                actions.add(action(inst.getStage(), ctx.patientName, ctx.bedNo, false,
                        "HIS 状态回读失败，本轮跳过", null, null));
                return;
            }
            // 对账在院只清「失联计数」：推进失败计数留给冷却用，清了冷却就永远不触发
            case IN_HOSPITAL -> ctx.notFoundStreak = 0;
        }

        // 失败冷却：冷却期内不重复撞同一个报错。连续失败按倍数退避（封顶 2 小时）——
        // 数据缺口这类补不动的失败，固定冷却会让同一句话每轮刷一遍，把 HIS 日志和留痕台账都糊掉。
        LocalDateTime lastAttempt = parseTs(ctx.lastAttemptAt);
        if (lastAttempt != null && ctx.failStreak > 0) {
            long cooldown = Math.min((long) cfg.getCooldownMinutes() * Math.max(1, ctx.failStreak), 120L);
            if (Duration.between(lastAttempt, LocalDateTime.now()).toMinutes() < cooldown) {
                actions.add(action(inst.getStage(), ctx.patientName, ctx.bedNo, true,
                        "失败冷却中，本轮跳过", null, null));
                return;
            }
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
            case InpatientWardActor.STAGE_DISCHARGE_READY -> {
                res = dischargeWhenDue(ctx, cfg);
                nextStage = InpatientWardActor.STAGE_DISCHARGE_READY;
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
            // 数据缺口（主诊断只有名称、字典也查不到码）：收尾挂起并拉黑这条住院，
            // 否则每一轮巡检都会重试同一个人、把同一条驳回刷满日志，且永远出不了院。
            if (res.extra() != null && Boolean.TRUE.equals(res.extra().get("blocked"))) {
                diagnosisBlocked.add(ctx.admissionId);
                persist.finishInstance(inst.getId(), "ABORTED", res.stage(), res.message(), null, ctxJson(ctx));
                actions.add(action(stage, ctx.patientName, ctx.bedNo, false,
                        "已挂起，待明确诊断后再出院", res.bizCode(), res.httpStatus()));
            }
            return;
        }

        // 推进成功即解除失败冷却（判据与失败计数成对，别让上一次的失败一直挂着冷却）
        ctx.failStreak = 0;

        if (InpatientWardActor.STAGE_DISCHARGED.equals(res.stage())) {
            // 出院是终态：收尾实例并计当日聚合。
            persist.addStep(inst.getId(), new SimPersistService.StepRecord(
                    res.stage(), null, null, res.httpStatus(), res.bizCode(), true, res.ms(), res.message()));
            // 死亡离院不是终点：证明与登记两条文书线接着走，走完才收尾（失败只留痕，不改出院结果）
            if (res.extra() != null && Boolean.TRUE.equals(res.extra().get("death"))) {
                runDeathChain(inst, ctx, res.extra(), actions);
            }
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
        // 跳过不是失败：留在院观察/等出院时点时，把阶段本身的说明（住院第几天、拟几时出院、为什么还在等）
        // 直接当下一动作展示，观察台上才有可读信息，不是一句「等待出院」的空白。
        persist.updateProgress(inst.getId(), target,
                res.skipped() ? res.message() : nextActionOf(target), ctxJson(ctx));
        advanced.increment();
        actions.add(action(target, ctx.patientName, ctx.bedNo, true, res.message(),
                res.bizCode(), res.httpStatus()));
    }

    /**
     * BILLED 阶段（在院观察）：按「临床路径计划出院时刻」分三段走——
     * <ol>
     *   <li>住院期内：补齐首日巡视文书（三测/护理记录 3 轮），之后安静在院；</li>
     *   <li>计划出院前 {@code dischargePrepLeadHours} 小时：出院预审（HIS 标准项草稿）→ 医生签出院评估 →
     *       写出院记录（病案文书 type=7）并提交签名，转入 DISCHARGE_READY；</li>
     *   <li>到计划出院时刻：结算 → 出院 → 床位释放 → 结束临床路径。</li>
     * </ol>
     *
     * <p>能不能出院由 HIS 出院接口校验（评估/结算/重复出院等门闩都在 HIS）；被拒就记失败冷却，不在仿真侧强行放行。
     */
    private InpatientWardActor.StageResult dischargeOrRound(SimRunInstance inst, WardContext ctx,
                                                            BizSimProperties.InpatientWard cfg,
                                                            List<Map<String, Object>> actions) {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime planAt = plannedDischargeOf(ctx, cfg);
        if (planAt == null) {
            return InpatientWardActor.StageResult.skip(InpatientWardActor.STAGE_BILLED, "缺少入院时间，算不出计划出院时刻");
        }
        // ① 到点出院：死亡离院不走出院评估（人已死，不签出院评估），直接结算按死亡办离院；
        //    常规出院：文书还没签的先补一轮文书（下一轮再结算），已签的直接结算出院
        if (!now.isBefore(planAt)) {
            int deathSeq = claimDeath(cfg);
            if (deathSeq > 0) {
                return deathDischarge(ctx, deathSeq);
            }
            if (!ctx.dischargeDocsReady) {
                InpatientWardActor.StageResult docs = actor.prepareDischargeDocs(ctx);
                if (!docs.ok()) {
                    if (isPrecheckVeto(docs.message())) {
                        return postponeDischarge(ctx, docs);
                    }
                    return docs;
                }
                return InpatientWardActor.StageResult.pass(InpatientWardActor.STAGE_DISCHARGE_READY,
                        docs.message() + "；已到计划出院时间（" + planAt.format(TS) + "），下一轮结算出院",
                        docs.extra());
            }
            return actor.settleAndDischarge(ctx);
        }
        // ② 临近出院：出院预审 + 出院评估签名 + 出院记录
        LocalDateTime prepAt = planAt.minusHours(Math.max(1, cfg.getDischargePrepLeadHours()));
        if (!now.isBefore(prepAt)) {
            if (ctx.dischargeDocsReady) {
                return InpatientWardActor.StageResult.skip(InpatientWardActor.STAGE_DISCHARGE_READY,
                        "出院文书已签，拟于 " + planAt.format(TS) + " 办理出院");
            }
            InpatientWardActor.StageResult docs = actor.prepareDischargeDocs(ctx);
            if (!docs.ok() && isPrecheckVeto(docs.message())) {
                return postponeDischarge(ctx, docs);
            }
            return docs;
        }
        // ③ 住院期内：补首日巡视文书，补齐后等待计划出院
        if (ctx.roundIndex >= 3) {
            return InpatientWardActor.StageResult.skip(InpatientWardActor.STAGE_BILLED,
                    "在院观察：住院第 " + ctx.stayDays() + " 天 / 计划 " + ctx.plannedLosDays
                            + " 天，拟 " + planAt.format(TS) + " 出院");
        }
        return actor.nursingRound(ctx, InpatientWardActor.STAGE_BILLED, ctx.roundIndex);
    }

    /**
     * 死亡后续文书（证明 + 登记）跑一遍，逐步写进留痕。
     *
     * <p>三种收尾口径按当天第几例轮换：第 1 例办到底（签发+打印+上报+登记确认），第 2 例停在已审核
     * 留着等医务科签发，第 3 例登记只存草稿等家属领联次——台账上因此每天都能看到不同状态的真实单据。
     *
     * <p>任何一步失败都只留痕：出院已经办完，人已死亡离院，证明办不办得下去不影响住院终态。
     */
    private void runDeathChain(SimRunInstance inst, WardContext ctx, Map<String, Object> extra,
                               List<Map<String, Object>> actions) {
        if (deathChain == null) {
            return;
        }
        String deathTime = extra.get("deathTime") == null ? "" : String.valueOf(extra.get("deathTime"));
        int seq = extra.get("deathSeq") instanceof Number n ? n.intValue() : 1;
        int mode = switch (seq) {
            case 1 -> DeathChainActor.MODE_FULL;
            case 2 -> DeathChainActor.MODE_AWAIT_ISSUE;
            default -> DeathChainActor.MODE_REGISTER_DRAFT;
        };
        RoleSession doctor = rolePool == null ? null : rolePool.doctorByEmployeeId(ctx.doctorId);
        List<Map<String, Object>> steps;
        try {
            steps = deathChain.run(ctx, deathTime, doctor, mode);
        } catch (Exception e) {
            log.warn("[住院仿真] 死亡后续文书异常 admissionId={}：{}", ctx.admissionId, e.toString());
            return;
        }
        boolean allOk = true;
        StringBuilder summary = new StringBuilder();
        for (Map<String, Object> s : steps) {
            boolean ok = Boolean.TRUE.equals(s.get("ok"));
            allOk = allOk && ok;
            String name = String.valueOf(s.get("step"));
            String msg = s.get("message") == null ? null : String.valueOf(s.get("message"));
            persist.addStep(inst.getId(), new SimPersistService.StepRecord(
                    "死亡文书-" + name, null, null,
                    s.get("httpStatus") instanceof Integer hs ? hs : null,
                    s.get("bizCode") instanceof Integer bc ? bc : null,
                    ok, 0L, msg));
            summary.append(summary.length() == 0 ? "" : " → ").append(name).append(ok ? "✓" : "×");
        }
        actions.add(action("DEATH_CHAIN", ctx.patientName, ctx.bedNo, allOk,
                "死亡后续：" + summary, null, null));
        log.info("[住院仿真] 死亡后续文书 admissionId={} 第 {} 例：{}", ctx.admissionId, seq, summary);
    }

    /** DISCHARGE_READY：出院文书已签，等到计划出院时刻结算办理出院。 */
    private InpatientWardActor.StageResult dischargeWhenDue(WardContext ctx, BizSimProperties.InpatientWard cfg) {
        LocalDateTime planAt = plannedDischargeOf(ctx, cfg);
        if (planAt == null || LocalDateTime.now().isBefore(planAt)) {
            return InpatientWardActor.StageResult.skip(InpatientWardActor.STAGE_DISCHARGE_READY,
                    "出院文书已签，拟于 " + (planAt == null ? "-" : planAt.format(TS)) + " 办理出院");
        }
        if (!ctx.dischargeDocsReady) {
            return actor.prepareDischargeDocs(ctx);
        }
        return dischargeOrDeath(ctx, cfg);
    }

    /**
     * 到点出院的两种去向：死亡离院（当天有名额时）或常规出院。
     *
     * <p>死亡离院不走出院预审/评估签名：人已经死了不签「出院评估」，直接结算 → 按死亡口径办离院。
     * 死亡名额领到手但结算或出院被 HIS 驳回时退回名额，留痕照常记失败。
     */
    private InpatientWardActor.StageResult dischargeOrDeath(WardContext ctx, BizSimProperties.InpatientWard cfg) {
        int seq = claimDeath(cfg);
        if (seq <= 0) {
            return actor.settleAndDischarge(ctx);
        }
        return deathDischarge(ctx, seq);
    }

    /** 办死亡离院并把「当天第几例」带进 extra，供后续文书按口径收尾；失败退回名额（留痕照常记失败）。 */
    private InpatientWardActor.StageResult deathDischarge(WardContext ctx, int seq) {
        InpatientWardActor.StageResult res = actor.deathDischarge(ctx);
        if (res.ok()) {
            res.extra().put("deathSeq", seq);
        } else {
            refundDeath();
        }
        return res;
    }

    /** HIS 出院预审判据：标准项没有全部达标就会这样说（不是系统故障，是临床还没到出院条件）。 */
    private boolean isPrecheckVeto(String message) {
        return message != null && message.startsWith("出院预审未通过");
    }

    /**
     * 出院预审未过：继续住院观察，把计划出院日顺延到明天上午再评一次。
     *
     * <p>真实医院每天查房都会重新判断能不能出院，不会因为「今天没达标」报错停摆；仿真这里也一样——
     * 按失败处理会进指数退避冷却，观察台上永远挂一句改不掉的红字，而患者其实只是还没到出院时候。
     * roundIndex 同步抬到 3：存量纳管患者的首日文书早已写完，别再每轮白跑一轮巡视。
     */
    private InpatientWardActor.StageResult postponeDischarge(WardContext ctx,
                                                             InpatientWardActor.StageResult docs) {
        LocalDateTime next = LocalDateTime.now().plusDays(1).withHour(9).withMinute(0).withSecond(0).withNano(0);
        ctx.plannedDischargeAt = next.format(TS);
        ctx.dischargeDocsReady = false;
        ctx.roundIndex = Math.max(ctx.roundIndex, 3);
        String reason = docs.message() == null ? "" : docs.message()
                .replace("出院预审未通过，HIS 不放行：", "").replace("出院预审未通过：", "");
        // next_action 列 varchar(64)：中文按字符算，留出前后固定文案，原因控制在 20 字内
        if (reason.length() > 20) {
            reason = reason.substring(0, 20) + "…";
        }
        return InpatientWardActor.StageResult.skip(InpatientWardActor.STAGE_BILLED,
                "继续住院观察（" + reason + "），计划出院顺延至 " + next.format(TS));
    }

    /** 计划出院时刻：优先用上下文里按临床路径/科室标准日抽样出的计划出院时刻，旧上下文退回固定时长口径。 */
    private LocalDateTime plannedDischargeOf(WardContext ctx, BizSimProperties.InpatientWard cfg) {        LocalDateTime plan = ctx.plannedDischargeTime();
        if (plan != null) {
            return plan;
        }
        LocalDateTime admit = ctx.admitAt();
        return admit == null ? null : admit.plusHours(cfg.getDischargeAfterHours());
    }

    /** 这一刻是否轮到推进这个在院实例（没到点的不回读 HIS、不占巡检时间）。 */
    private boolean dueForDischargeWork(String stage, WardContext ctx, BizSimProperties.InpatientWard cfg) {
        LocalDateTime planAt = plannedDischargeOf(ctx, cfg);
        if (planAt == null) {
            return true;
        }
        LocalDateTime now = LocalDateTime.now();
        if (InpatientWardActor.STAGE_DISCHARGE_READY.equals(stage)) {
            return !now.isBefore(planAt);
        }
        if (ctx.roundIndex < 3) {
            return true;
        }
        return !now.isBefore(planAt.minusHours(Math.max(1, cfg.getDischargePrepLeadHours())));
    }

    // ── 在院未纳管患者的补纳（重启遗留 / 历史存量）──────────────

    /**
     * 把「HIS 在院、但状态机没有在途实例」的仿真患者补成 RUNNING 实例（stage=BILLED）：
     * 用 HIS 入院单的入院时间做已住院时长，按科室标准住院日抽计划住院日与计划出院时刻（落在过去则尽快走
     * 预审→出院），此后每轮巡检与正常新收患者一样按临床路径推进出院。
     */
    private void adoptInWard(RolePool pool, List<SimRunInstance> running,
                             BizSimProperties.InpatientWard cfg, List<Map<String, Object>> actions) {
        if (persist == null) {
            return;
        }
        RoleSession reader = pool.one("admin");
        if (reader == null) {
            reader = pool.one("cashier");
        }
        if (reader == null) {
            return;
        }
        Set<Long> covered = new java.util.HashSet<>();
        for (SimRunInstance inst : running) {
            WardContext c = parseCtx(inst.getDetailJson());
            if (c != null && c.admissionId > 0) {
                covered.add(c.admissionId);
            }
        }
        int budget = Math.max(0, cfg.getMaxInWard() - running.size());
        if (budget <= 0) {
            return;
        }
        int adopted = 0;
        int pages = Math.max(1, cfg.getDailyChargePages());
        for (int pageNum = 1; pageNum <= pages && adopted < budget; pageNum++) {
            CallResult r = http.get("/patient/inpatient/listPage?admitStatus=1&pageNum=" + pageNum
                    + "&pageSize=200", reader.token());
            if (r.bizCode() != 200) {
                log.warn("纳管在院患者：在院列表第 {} 页读取失败：{}", pageNum, r.message());
                break;
            }
            JsonNode records = r.data().path("records");
            if (!records.isArray() || records.isEmpty()) {
                break;
            }
            for (JsonNode n : records) {
                if (adopted >= budget) {
                    break;
                }
                long admissionId = n.path("admissionId").asLong(0);
                long patientId = n.path("patientId").asLong(0);
                if (admissionId <= 0 || patientId <= 0 || covered.contains(admissionId)
                        || diagnosisBlocked.contains(admissionId)) {
                    continue;
                }
                try {
                    WardContext ctx = ctxFromHisRow(n);
                    // 纳管前先体检主诊断：出院预审按主诊断编码查病种标准，只有名称、补不到码的病例
                    // 一进状态机就会被驳回，还会每轮重试刷屏。能补的在这里补完再纳管。
                    WardCaseCoding.MainDiagState diag = ensureMainDiagnosis(pool, ctx);
                    if (diag == WardCaseCoding.MainDiagState.UNKNOWN) {
                        // 读不到首页（HIS 不可达/无权限）：本轮先不纳管，别把「读不到」当成「没有诊断」
                        continue;
                    }
                    if (diag == WardCaseCoding.MainDiagState.MISSING) {
                        diagnosisBlocked.add(admissionId);
                        log.info("纳管跳过：主诊断只有名称且补不到 ICD 编码 admissionId={} patient={} 诊断={}",
                                admissionId, ctx.patientName, ctx.diagnosisName);
                        continue;
                    }
                    String next = "在院观察：住院第 " + ctx.stayDays() + " 天 / 计划 " + ctx.plannedLosDays
                            + " 天，拟 " + ctx.plannedDischargeAt + " 出院";
                    Long instanceId = persistContext(ctx, InpatientWardActor.STAGE_BILLED, next, true);
                    if (instanceId == null) {
                        continue;
                    }
                    SimRunInstance created = persist.getInstance(instanceId);
                    if (created != null) {
                        running.add(created);
                    }
                    covered.add(admissionId);
                    adopted++;
                    actions.add(action("纳管", ctx.patientName, ctx.bedNo, true,
                            "在院患者纳管（入院 " + ctx.admitTime + "，计划住院 " + ctx.plannedLosDays + " 天）",
                            null, null));
                    // 纳管的是「已经住进来几天」的存量，入院护理评估常在这之前就漏了：
                    // 按入院时刻补录五类量表（HIS 侧已有评估则跳过），补不上也不耽误继续走出院
                    if (assessBackfilledThisSweep < cfg.getAssessBackfillPerRound()) {
                        try {
                            InpatientWardActor.StageResult ar = actor.backfillAdmissionAssessments(ctx);
                            if (ar.ok()) {
                                assessBackfilledThisSweep++;
                                actions.add(action("纳管补评估", ctx.patientName, ctx.bedNo, true,
                                        ar.message(), null, null));
                            } else {
                                log.debug("纳管补评估未成功 admissionId={}：{}", admissionId, ar.message());
                            }
                        } catch (Exception e) {
                            log.debug("纳管补评估异常 admissionId={}：{}", admissionId, e.getMessage());
                        }
                    }
                } catch (Exception e) {
                    log.warn("纳管住院 {} 失败：{}", admissionId, e.getMessage());
                }
            }
        }
        if (adopted > 0) {
            log.info("住院状态机纳管在院未覆盖患者 {} 人", adopted);
        }
    }

    /** 纳管前的主诊断体检：按科室取医生会话，能补就补；诊断本身不具体时按落地科室确诊一个再补。 */
    private WardCaseCoding.MainDiagState ensureMainDiagnosis(RolePool pool, WardContext ctx) {
        RoleSession doctor = pool.loginDoctorForDept(ctx.deptId);
        if (doctor == null) {
            doctor = pool.one("doctor");
        }
        if (doctor == null) {
            return WardCaseCoding.MainDiagState.UNKNOWN;
        }
        WardCaseCoding.MainDiagState state = WardCaseCoding.fixMainDiagnosis(http, doctor, ctx.admissionId,
                ctx.diagnosisIcd(), ctx.diagnosisName);
        if (state != WardCaseCoding.MainDiagState.MISSING) {
            return state;
        }
        // 入院诊断本身就是不具体口径（急诊待查/发热待查/多发伤待排）：住院后经检查明确诊断是真实临床过程，
        // 按落地病区科室取一条该科常见确诊病种补进首页。病名与编码取自 WardDiagnosis 成对维护的清单，
        // 不按名称模糊猜码；补上才纳管，补不上仍交人工明确诊断。
        WardDiagnosis.Case settled = WardDiagnosis.pick(ctx.deptName, ctx.wardName, ctx.ageDays, ctx.gender);
        if (settled == null || settled.icd() == null || settled.icd().isBlank()) {
            return state;
        }
        WardCaseCoding.MainDiagState retried = WardCaseCoding.fixMainDiagnosis(http, doctor, ctx.admissionId,
                settled.icd(), settled.name());
        if (retried == WardCaseCoding.MainDiagState.OK) {
            log.info("纳管前明确诊断 admissionId={} 入院诊断=[{}] → 确诊={}({})",
                    ctx.admissionId, ctx.diagnosisName, settled.name(), settled.icd());
            ctx.diagnosisName = settled.name();
            ctx.diagnosisCode = settled.icd();
        }
        return retried;
    }

    /** 用 HIS 在院列表的一行还原编排上下文（计划住院日/计划出院时刻按入院时间重新抽样）。 */
    private WardContext ctxFromHisRow(JsonNode n) {
        WardContext ctx = new WardContext();
        ctx.admissionId = n.path("admissionId").asLong(0);
        ctx.patientId = n.path("patientId").asLong(0);
        ctx.patientNo = n.path("patientNo").asText("");
        ctx.patientName = n.path("patientName").asText("");
        ctx.deptId = n.path("deptId").asLong(0);
        ctx.deptName = n.path("deptName").asText("");
        ctx.wardId = n.path("wardId").asLong(0);
        ctx.wardName = n.path("wardName").asText("");
        ctx.bedId = n.path("bedId").asLong(0);
        ctx.bedNo = n.path("bedNo").asText("");
        ctx.doctorId = n.path("doctorId").asLong(0);
        ctx.doctorName = n.path("doctorName").asText("");
        ctx.gender = n.path("gender").asInt(0);
        int age = n.path("age").asInt(0);
        ctx.ageDays = age > 0 ? age * 365 : -1;
        ctx.diagnosisName = n.path("diagnosis").asText("");
        if (ctx.diagnosisName.isBlank()) {
            ctx.diagnosisName = n.path("admitDiagnosisName").asText("");
        }
        ctx.diagnosisCode = n.path("diagnosisCode").asText("");
        if (ctx.diagnosisCode.isBlank()) {
            ctx.diagnosisCode = n.path("admitDiagnosisCode").asText("");
        }
        if (ctx.diagnosisName.isBlank() && ctx.diagnosisCode.isBlank()) {
            // 入院单连诊断名称都没有：按收治科室/年龄/性别补一条成对的（名称与编码同时给）
            WardDiagnosis.Case fallback = WardDiagnosis.pick(ctx.deptName, ctx.wardName,
                    ctx.ageDays < 0 ? 30 * 365 : ctx.ageDays, ctx.gender);
            ctx.diagnosisName = fallback.name();
            ctx.diagnosisCode = fallback.icd();
        }
        // 有名称无编码不在这里补：编码按名称反查 ICD-10 字典（WardCaseCoding#fixMainDiagnosis），
        // 按科室随机补一个会给「腰椎间盘突出症」配上肺炎编码，DRG 分组与病案质控当场穿帮
        String ins = n.path("insuranceType").asText("");
        ctx.insured = ins != null && !ins.isBlank() && !"0".equals(ins) && !"自费".equals(ins);
        ctx.insuranceType = ins;
        String admitText = n.path("admitTime").asText("");
        LocalDateTime admitAt = parseTs(admitText.length() >= 19
                ? admitText.substring(0, 19).replace('T', ' ') : admitText);
        if (admitAt == null) {
            admitAt = LocalDateTime.now().withNano(0);
        }
        ctx.admitTime = admitAt.format(TS);
        ctx.plannedLosDays = com.cs.simlab.biz.journey.WardStayPlan.plannedLosDays(ctx.deptName, 0);
        ctx.plannedDischargeAt = com.cs.simlab.biz.journey.WardStayPlan
                .plannedDischargeAt(admitAt, ctx.plannedLosDays).format(TS);
        ctx.certReady = true;
        ctx.lastStageAt = admitAt.format(TS);
        ctx.note = "在院未纳管患者，补纳为 BILLED 实例";
        return ctx;
    }

    // ── 留痕与看板 ──────────────────────────────────────────

    private Long persistContext(WardContext ctx, String stage, String nextAction, boolean adopt) {
        if (persist == null) {
            return null;
        }
        try {
            String idem = BIZ + ":" + ctx.patientId + ":" + ctx.admissionId;
            SimPersistService.InstanceCreate create = new SimPersistService.InstanceCreate(
                    BIZ, ctx.patientName, ctx.patientId, ctx.patientName,
                    ctx.deptId, ctx.wardName, ctx.doctorName, String.valueOf(ctx.admissionId),
                    stage, nextAction, idem, ctxJson(ctx));
            return adopt ? persist.adoptInstance(create) : persist.startInstance(create);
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

    /**
     * 病案首页「其他诊断 + 手术操作」补数：扫在院住院单，缺其他诊断的自带 1~2 条 CC/MCC 与对应术式。
     *
     * <p>为什么要有这个口子：状态机从本轮起会在出院结算前造这份数据，但在院那批存量住院单
     * 首页只有主诊断，DRG 恒落基础组、医保清单报盘也没有 CC/MCC 段。
     * 只补在院单：出院后首页已归档（saveSummary 直接拒），历史单据按归档口径不回写。
     * 它是一次性补历史，不是日常链路——观察台不暴露按钮，只在 IDE/直连联调时手动跑一轮。
     *
     * <p>已有其他诊断的不占本次名额：否则重复调用永远停在同一批已补齐的单子上。
     *
     * @param limit 本次最多扫多少张住院单（0 取 50，上限 500）：每张都要读一次首页详情，别一口吃下全院
     */
    public synchronized Map<String, Object> caseCodingSweep(int limit) {
        RolePool pool = ensureActor();
        if (pool == null) {
            return Map.of("skipped", "岗位池未就绪");
        }
        RoleSession reader = pool.one("admin");
        if (reader == null) {
            reader = pool.one("cashier");
        }
        if (reader == null) {
            return Map.of("skipped", "无只读会话（admin/收费员）");
        }
        int max = limit <= 0 ? 50 : Math.min(limit, 500);
        int scanned = 0;   // 真正尝试写数的（已有其他诊断的不占名额，否则第二遍永远停在同一批人身上）
        int already = 0;   // 首页已经造过，跳过
        int filled = 0;
        int skipped = 0;
        List<String> reasons = new ArrayList<>();
        for (int pageNum = 1; pageNum <= 60 && scanned < max; pageNum++) {
            CallResult r = http.get("/patient/inpatient/listPage?admitStatus=0&pageNum=" + pageNum
                    + "&pageSize=100", reader.token());
            if (r.bizCode() != 200) {
                reasons.add("在院列表第 " + pageNum + " 页读取失败：" + r.message());
                break;
            }
            JsonNode records = r.data().path("records");
            if (!records.isArray() || records.isEmpty()) {
                break;
            }
            for (JsonNode n : records) {
                if (scanned >= max) {
                    break;
                }
                long admissionId = n.path("admissionId").asLong(0);
                long deptId = n.path("deptId").asLong(0);
                int age = n.path("age").asInt(-1);
                if (admissionId <= 0) {
                    continue;
                }
                // 病案首页写入口按岗位收口到执业医师/科主任，且只能写本科室患者：按患者科室取医生
                RoleSession doctor = deptId > 0 ? pool.loginDoctorForDept(deptId) : null;
                if (doctor == null) {
                    doctor = pool.one("doctor");
                }
                if (doctor == null) {
                    skipped++;
                    continue;
                }
                String err;
                try {
                    err = WardCaseCoding.writeForAdmission(http, doctor, admissionId, age < 0 ? -1 : age * 365);
                } catch (Exception e) {
                    err = "异常：" + e.getMessage();
                }
                if (err == null) {
                    scanned++;
                    filled++;
                } else if (err.contains("已有其他诊断")) {
                    already++;
                } else {
                    scanned++;
                    skipped++;
                    if (!err.contains("无可用合并症")
                            && !err.contains("无主要诊断") && reasons.size() < 10) {
                        reasons.add(admissionId + " " + err);
                    }
                }
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scanned", scanned);
        out.put("filled", filled);
        out.put("already", already);
        out.put("skipped", skipped);
        out.put("failures", reasons);
        log.info("[ward] 病案首页其他诊断/手术补数：尝试 {} 张，补齐 {} 张，已造过 {} 张，跳过 {} 张",
                scanned, filled, already, skipped);
        return out;
    }

    /** 看板状态：在院仿真患者列表 + 本轮汇总。 */
    public Map<String, Object> statusMap() {        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", props.getInpatientWard().isEnabled());
        m.put("config", Map.of(
                "maxInWard", props.getInpatientWard().getMaxInWard(),
                "dischargeAfterHours", props.getInpatientWard().getDischargeAfterHours(),
                "dischargePrepLeadHours", props.getInpatientWard().getDischargePrepLeadHours(),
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
                row.put("plannedLosDays", ctx == null ? null : ctx.plannedLosDays);
                row.put("plannedDischargeAt", ctx == null ? null : ctx.plannedDischargeAt);
                row.put("dischargeDocsReady", ctx != null && ctx.dischargeDocsReady);
                if (ctx != null && ctx.admitAt() != null) {
                    row.put("hoursInWard", Duration.between(ctx.admitAt(), LocalDateTime.now()).toHours());
                    row.put("stayDays", ctx.stayDays());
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
        if (deathChain == null) {
            deathChain = new DeathChainActor(http, pool);
        }
        rolePool = pool;
        return pool;
    }

    /**
     * 领一个当天死亡名额：当天目标在 {@code deathPerDayMin~deathPerDayMax} 之间随机（2~3 例），
     * 名额未用完时按 {@code deathChance} 概率把这一位「到点出院」的患者改成死亡离院。
     *
     * <p>只在「到点出院」这一个点判断，不额外造死亡患者：死亡是出院的一种去向，
     * 仿真侧不凭空让人死，床位、诊断、住院日、结算都还是这条住院线上原本的数据。
     *
     * @return 当天第几例死亡（1 起）；0 表示这轮不出死亡
     */
    private synchronized int claimDeath(BizSimProperties.InpatientWard cfg) {
        int max = Math.max(0, cfg.getDeathPerDayMax());
        if (max <= 0) {
            return 0;
        }
        String today = LocalDate.now().toString();
        if (!today.equals(deathDay)) {
            deathDay = today;
            int min = Math.min(Math.max(0, cfg.getDeathPerDayMin()), max);
            deathTarget = min + (max > min ? deathRand.nextInt(max - min + 1) : 0);
            deathDone = 0;
            if (deathTarget > 0) {
                log.info("[住院仿真] {} 死亡名额 {} 例", today, deathTarget);
            }
        }
        if (deathDone >= deathTarget || deathRand.nextDouble() >= cfg.getDeathChance()) {
            return 0;
        }
        deathDone++;
        return deathDone;
    }

    /** 死亡名额已领但结算/出院失败：把名额退回去，下一轮换人（别让一例失败吃掉整天的额度）。 */
    private synchronized void refundDeath() {
        if (deathDone > 0) {
            deathDone--;
        }
    }

    private String nextActionOf(String stage) {
        return switch (stage) {
            case InpatientWardActor.STAGE_ORDER_WRITTEN -> "待护士校对医嘱";
            case InpatientWardActor.STAGE_ORDER_VERIFIED -> "待完成入院护理评估";
            case InpatientWardActor.STAGE_ASSESSED -> "待首班护理文书";
            case InpatientWardActor.STAGE_NURSING_RECORDED -> "待执行医嘱并计费";
            case InpatientWardActor.STAGE_ORDERS_EXECUTED -> "待核对住院日清单";
            case InpatientWardActor.STAGE_BILLED -> "在院观察，按临床路径计划等待出院";
            case InpatientWardActor.STAGE_DISCHARGE_READY -> "出院预审/评估/出院记录已签，到点办理出院";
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
