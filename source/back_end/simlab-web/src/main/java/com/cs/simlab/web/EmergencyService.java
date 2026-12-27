package com.cs.simlab.web;

import com.cs.simlab.common.util.SimRand;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.biz.journey.EmergencyActor;
import com.cs.simlab.biz.journey.EmergencyActor.StageResult;
import com.cs.simlab.biz.journey.EmergencyActor.Visit;
import com.cs.simlab.biz.journey.RolePool;
import com.cs.simlab.biz.journey.RoleSession;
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
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;

/**
 * 急诊动线状态机：登记 → 候诊（可复评）→ 接诊 → 留观/转住院/离院/死亡。
 *
 * <p>急诊不是一条可以一口气跑完的链路：候诊要等，留观要跨小时，结局还分四条。
 * 所以按轮次推进，和住院在院状态机同构——每轮回读 HIS 确认这条急诊还在、走到哪一步，
 * 再决定下一步动作；编排上下文（急诊记录 ID、床位、阶段）落仿真留痕库，临床事实以 HIS 为准。
 *
 * <p>看板只读：这里不暴露「手动接诊/手动离院」按钮，节奏由 {@code tick-seconds} 自己走。
 */
@Service
public class EmergencyService {

    private static final Logger log = LoggerFactory.getLogger(EmergencyService.class);
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final String BIZ = "EMERGENCY";

    private final BizSimProperties props;
    private final JourneyService journey;
    private final SimPersistService persist;
    private final ObjectMapper objectMapper;
    private final JsonHttp http;

    private volatile EmergencyActor actor;

    private final LongAdder registered = new LongAdder();
    private final LongAdder reevaluated = new LongAdder();
    private final LongAdder accepted = new LongAdder();
    private final LongAdder observed = new LongAdder();
    private final LongAdder admitted = new LongAdder();
    private final LongAdder discharged = new LongAdder();
    private final LongAdder died = new LongAdder();
    private final LongAdder failed = new LongAdder();
    private final LongAdder reconciled = new LongAdder();
    private final LongAdder overdueClosed = new LongAdder();
    private final LongAdder waitAccepted = new LongAdder();
    private final LongAdder waitSkipped = new LongAdder();
    private final LongAdder treatingClosed = new LongAdder();
    private final LongAdder treatingSkipped = new LongAdder();

    /** 启动首轮全量扫一遍留观，把上一次进程留下的单收干净；之后每轮只按配额扫。 */
    private volatile boolean bootSwept = false;
    /** 候诊兜底首轮同样全量扫，之后按配额。 */
    private volatile boolean waitBootSwept = false;
    /** 诊治中兜底首轮同样全量扫，之后按配额。 */
    private volatile boolean treatingBootSwept = false;

    /** 候诊兜底单步失败冷却：键「WAIT_ACCEPT@急诊ID」，同一处报错别每轮都撞。 */
    private final Map<String, LocalDateTime> waitCooldown = new java.util.concurrent.ConcurrentHashMap<>();

    /** 最近一轮巡检汇总，看板只读展示。 */
    private volatile Map<String, Object> lastWatch = Map.of();

    /** 最近一轮留观兜底汇总：在观多少、超时多少、最长多久、这轮办了几条。 */
    private volatile Map<String, Object> lastOverdue = Map.of();

    public EmergencyService(BizSimProperties props, JourneyService journey,
                            SimPersistService persist, ObjectMapper objectMapper) {
        this.props = props;
        this.journey = journey;
        this.persist = persist;
        this.objectMapper = objectMapper;
        this.http = new JsonHttp(props.getBaseUrl());
    }

    // ── 巡检主流程 ──────────────────────────────────────────

    public synchronized Map<String, Object> sweep() {
        BizSimProperties.Emergency cfg = props.getEmergency();
        if (!cfg.isEnabled()) {
            return Map.of("skipped", "急诊动线未启用（emergency.enabled=false）");
        }
        if (persist == null) {
            // 没有留痕库就没有编排上下文：登记出去也认不回来，下一批又会重复登记
            return Map.of("skipped", "留痕库不可用，暂不登记");
        }
        RolePool pool = ensurePool();
        if (pool == null) {
            Map<String, Object> skip = Map.of("skipped", "岗位池未就绪");
            lastWatch = skip;
            return skip;
        }

        List<SimRunInstance> running = persist == null ? List.of() : new ArrayList<>(persist.listRunning(BIZ));
        List<Map<String, Object>> actions = new ArrayList<>();

        // 1. 准入：在诊数没到上限，本轮按配额登记。
        int budget = Math.max(0, cfg.getNewPerRound());
        for (int i = 0; i < budget && running.size() < cfg.getMaxInFlight(); i++) {
            SimRunInstance created = registerNew(cfg, actions);
            if (created != null) {
                running.add(created);
            }
        }

        // 2. 推进：对账 → 按阶段走下一步。
        for (SimRunInstance inst : running) {
            Visit v = parseCtx(inst.getDetailJson());
            if (v == null || v.emergencyId <= 0) {
                continue;
            }
            try {
                advanceOne(inst, v, cfg, actions);
            } catch (Exception e) {
                failed.increment();
                log.warn("急诊实例 {} 推进异常：{}", inst.getId(), e.getMessage());
                actions.add(action(inst.getStage(), v.patientName, false, "推进异常：" + e.getMessage(), null, null));
            }
        }

        // 3. 候诊兜底：HIS 里还挂着候诊、又没有在途实例（进程重启被丢、或压根没实例）的单，
        //    直接按号主医生认领接诊，别让超时候诊一直挂在大厅。
        sweepWaiting(cfg, pool, actions);

        // 4. 诊治中兜底：接诊后卡在诊治中、超过滞留线还没结论的遗弃单，按配比给转归。
        sweepTreating(cfg, pool, actions);

        // 5. 留观兜底：HIS 里还挂着、又超过收尾线的留观单，本轮一律给结论。
        //    放在推进之后，是因为推进已经处理了本进程在途的单，剩下的才是没人管的。
        sweepOverdue(cfg, pool, actions);

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("inFlight", running.size());
        m.put("registered", registered.sum());
        m.put("reevaluated", reevaluated.sum());
        m.put("accepted", accepted.sum());
        m.put("waitAccepted", waitAccepted.sum());
        m.put("waitSkipped", waitSkipped.sum());
        m.put("treatingClosed", treatingClosed.sum());
        m.put("treatingSkipped", treatingSkipped.sum());
        m.put("observed", observed.sum());
        m.put("admitted", admitted.sum());
        m.put("discharged", discharged.sum());
        m.put("died", died.sum());
        m.put("failed", failed.sum());
        m.put("reconciled", reconciled.sum());
        m.put("overdueClosed", overdueClosed.sum());
        m.put("actions", actions);
        lastWatch = m;
        return m;
    }

    /** 登记一位新患者：分级抽样 → 主诉/诊断/体征/绿色通道 → 落一条在途实例。 */
    private SimRunInstance registerNew(BizSimProperties.Emergency cfg, List<Map<String, Object>> actions) {
        int level = EmergencyActor.pickLevel(cfg.getLevel1Ratio(), cfg.getLevel2Ratio(), cfg.getLevel3Ratio());
        Visit v = new Visit();
        v.deptId = cfg.getDeptId();
        v.deptName = cfg.getDeptName();
        v.level = level;
        v.zone = EmergencyActor.zoneOf(level);
        v.chiefComplaint = EmergencyActor.chiefComplaintOf(level);
        v.diagnosis = EmergencyActor.diagnosisOf(v.chiefComplaint);
        v.greenChannel = EmergencyActor.greenChannelOf(v.chiefComplaint);
        v.vitalSigns = EmergencyActor.vitalsOf(level);
        v.consciousness = EmergencyActor.consciousnessOf(level);

        StageResult res = actor.register(v);
        if (!res.ok()) {
            failed.increment();
            appendStep(null, res, "/emergency/register");
            actions.add(action(EmergencyActor.STAGE_WAITING, "", false, res.message(),
                    res.bizCode(), res.httpStatus()));
            return null;
        }
        registered.increment();
        Long instanceId = persistContext(v, EmergencyActor.STAGE_WAITING, "候诊，等待接诊");
        appendStep(instanceId, res, "/emergency/register");
        actions.add(action(EmergencyActor.STAGE_WAITING, v.patientName, true, res.message(),
                res.bizCode(), res.httpStatus()));
        return instanceId == null ? null : persist.getInstance(instanceId);
    }

    /** 单个在途实例：先对账 HIS，再按阶段推进。 */
    private void advanceOne(SimRunInstance inst, Visit v, BizSimProperties.Emergency cfg,
                            List<Map<String, Object>> actions) {
        RoleSession triage = journey.pool() == null ? null : journey.pool().one("ertriage");
        if (triage != null) {
            JsonNode row = actor.findRow(triage.token(), v.patientName, v.patientId);
            if (row == null) {
                v.failStreak++;
                persist.updateProgress(inst.getId(), inst.getStage(), "回读 HIS 未查到该急诊记录", ctxJson(v));
                if (v.failStreak >= cfg.getMaxNotFoundRounds()) {
                    persist.reconcileStatus(inst.getId(), "ABORTED", inst.getStage(),
                            "连续 " + v.failStreak + " 轮回读 HIS 查无此急诊记录，兜底收尾");
                    failed.increment();
                    actions.add(action(inst.getStage(), v.patientName, false,
                            "对账失联，兜底收尾（" + v.failStreak + " 轮未查到）", null, null));
                } else {
                    actions.add(action(inst.getStage(), v.patientName, false,
                            "回读 HIS 未查到急诊记录（第 " + v.failStreak + " 次）", null, null));
                }
                return;
            }
            v.failStreak = 0;
            int hisStatus = row.path("emergencyStatus").asInt(1);
            if (hisStatus >= 4) {
                // HIS 已闭环：仿真实例对账收尾，不再重复推结局
                reconciled.increment();
                String stage = switch (hisStatus) {
                    case 4 -> EmergencyActor.STAGE_ADMITTED;
                    case 6 -> EmergencyActor.STAGE_DEAD;
                    default -> EmergencyActor.STAGE_DISCHARGED;
                };
                persist.finishInstance(inst.getId(), "SUCCESS", stage,
                        "HIS 侧已闭环（状态 " + hisStatus + "），实例对账收尾", null, ctxJson(v));
                countOutcome(stage);
                actions.add(action(inst.getStage(), v.patientName, true,
                        "对账：HIS 已闭环，实例收尾", null, null));
                return;
            }
            // HIS 是唯一事实源：HIS 的状态已经走到前面、本地阶段还落在后面时，直接跟过去。
            // 会出现这种"本地落后"的情形：人工在 HIS 里接诊了、另一个实例先抢到了、进程重启把上下文丢了。
            // 不跟的话，本地就会拿旧阶段一直重打接口（接诊被拒"已由 XX 接诊"、留观被拒"已在留观"），
            // 单子卡在原地，而 HIS 那边其实早就在往下走了。
            String hisStage = switch (hisStatus) {
                case 1 -> EmergencyActor.STAGE_WAITING;
                case 2 -> EmergencyActor.STAGE_ACCEPTED;
                case 3 -> EmergencyActor.STAGE_OBSERVED;
                default -> null;
            };
            if (hisStage != null && !isTerminal(v.stage) && stageRank(hisStage) > stageRank(v.stage)) {
                String from = stageText(v.stage);
                v.stage = hisStage;
                // 医生姓名也以 HIS 为准：本地记的是"谁去点的按钮"，跟真接诊的大夫不是一回事
                String hisDoctor = row.path("doctorName").asText("");
                if (!hisDoctor.isBlank()) {
                    v.doctorName = hisDoctor;
                }
                if (stageRank(hisStage) >= stageRank(EmergencyActor.STAGE_ACCEPTED)
                        && (v.acceptedAt == null || v.acceptedAt.isBlank())) {
                    v.acceptedAt = LocalDateTime.now().format(TS);
                }
                if (EmergencyActor.STAGE_OBSERVED.equals(hisStage)
                        && (v.observedAt == null || v.observedAt.isBlank())) {
                    LocalDateTime obs = parseAnyTs(row.path("observationStartTime").asText(""));
                    v.observedAt = (obs == null ? LocalDateTime.now() : obs).format(TS);
                    v.bedNo = row.path("observationBed").asText(v.bedNo == null ? "" : v.bedNo);
                }
                persist.updateProgress(inst.getId(), hisStage,
                        "HIS 状态为准，本地阶段对齐（" + from + " → " + stageText(hisStage) + "）", ctxJson(v));
                actions.add(action(hisStage, v.patientName, true,
                        "对账：HIS 已在" + stageText(hisStage) + "，本地跟进", null, null));
                return;
            }
        }

        // 失败冷却
        LocalDateTime lastAttempt = parseTs(v.lastActionAt);
        if (lastAttempt != null && v.failStreak > 0
                && Duration.between(lastAttempt, LocalDateTime.now()).toMinutes() < cfg.getCooldownMinutes()) {
            actions.add(action(inst.getStage(), v.patientName, true, "失败冷却中，本轮跳过", null, null));
            return;
        }

        String stage = v.stage == null ? EmergencyActor.STAGE_WAITING : v.stage;
        StageResult res;
        String path = "";
        switch (stage) {
            case EmergencyActor.STAGE_WAITING -> {
                LocalDateTime registeredAt = v.registeredTime();
                long waited = registeredAt == null ? Long.MAX_VALUE
                        : Duration.between(registeredAt, LocalDateTime.now()).toSeconds();
                if (waited < cfg.getWaitSeconds()) {
                    actions.add(action(stage, v.patientName, true,
                            "候诊中（已等 " + waited + " 秒 / " + cfg.getWaitSeconds() + " 秒）", null, null));
                    return;
                }
                // 候诊超时：先按概率复评上调，再在下一轮接诊
                if (!v.reevaluated && v.level > 1
                        && SimRand.r().nextDouble() < cfg.getReevalRatio()) {
                    res = actor.reevaluate(v);
                    path = "/emergency/reevaluate";
                    if (res.ok() && !res.skipped()) {
                        reevaluated.increment();
                    }
                } else {
                    res = actor.accept(v);
                    path = "/emergency/updateStatus";
                    if (res.ok()) {
                        accepted.increment();
                    }
                }
            }
            case EmergencyActor.STAGE_ACCEPTED -> {
                LocalDateTime acceptedAt = v.acceptedTime();
                long treated = acceptedAt == null ? Long.MAX_VALUE
                        : Duration.between(acceptedAt, LocalDateTime.now()).toSeconds();
                if (treated < cfg.getTreatSeconds()) {
                    actions.add(action(stage, v.patientName, true,
                            "诊治中（已 " + treated + " 秒 / " + cfg.getTreatSeconds() + " 秒）", null, null));
                    return;
                }
                double roll = SimRand.r().nextDouble();
                boolean critical = criticalForIcu(v, cfg);
                if (critical && actor.icuBedAvailable(props.getIcuWatch().getDeptId(), props.getIcuWatch().getMaxInIcu())) {
                    // 危重 + ICU 有空床：直接收入 ICU 病区（待分床），由 ICU 分床入科接手
                    res = actor.admitToIcu(v, props.getIcuWatch().getDeptId());
                    path = "/emergency/admit";
                    if (!res.ok()) {
                        log.warn("[急诊仿真] 转 ICU 失败，回退普通出口：{}", res.message());
                        res = null;
                    }
                } else if (critical) {
                    // 危重但 ICU 满床：留在急诊抢救室/留观等床，不下发普通病房
                    res = actor.observe(v);
                    path = "/emergency/updateStatus";
                    log.info("[急诊仿真] {} 危重但 ICU 满床，转留观等床", v.patientName);
                } else {
                    res = null;
                }
                if (res == null) {
                    if (roll < cfg.getDeathRatio()) {
                        res = actor.die(v);
                        path = "/emergency/updateStatus";
                    } else if (roll < cfg.getDeathRatio() + cfg.getObserveRatio()) {
                        res = actor.observe(v);
                        path = "/emergency/updateStatus";
                    } else if (roll < cfg.getDeathRatio() + cfg.getObserveRatio() + cfg.getAdmitRatio()) {
                        res = actor.admit(v);
                        path = "/emergency/admit";
                    } else {
                        res = actor.discharge(v);
                        path = "/emergency/updateStatus";
                    }
                }
            }
            case EmergencyActor.STAGE_OBSERVED -> {
                LocalDateTime observedAt = v.observedTime();
                long inObs = observedAt == null ? Long.MAX_VALUE
                        : Duration.between(observedAt, LocalDateTime.now()).toMinutes();
                if (inObs < cfg.getObserveMinutes()) {
                    actions.add(action(stage, v.patientName, true,
                            "留观中（已 " + inObs + " 分钟 / " + cfg.getObserveMinutes() + " 分钟）", null, null));
                    return;
                }
                res = null;
                boolean critical = criticalForIcu(v, cfg);
                if (critical) {
                    if (actor.icuBedAvailable(props.getIcuWatch().getDeptId(), props.getIcuWatch().getMaxInIcu())) {
                        res = actor.admitToIcu(v, props.getIcuWatch().getDeptId());
                        path = "/emergency/admit";
                        if (!res.ok()) {
                            log.warn("[急诊仿真] 留观转 ICU 失败，回退普通出口：{}", res.message());
                            res = null;
                        }
                    } else {
                        // 留观等床：ICU 没床就不下发普通病房，下一轮再看
                        actions.add(action(stage, v.patientName, true, "ICU 满床，留观等床", null, null));
                        return;
                    }
                }
                if (res == null) {
                    if (SimRand.r().nextDouble() < 0.6) {
                        res = actor.admit(v);
                        path = "/emergency/admit";
                    } else {
                        res = actor.discharge(v);
                        path = "/emergency/updateStatus";
                    }
                }
            }
            default -> {
                actions.add(action(stage, v.patientName, false, "未知阶段，跳过", null, null));
                return;
            }
        }

        if (res == null) {
            return;
        }
        if (!res.ok()) {
            v.failStreak++;
            v.lastActionAt = LocalDateTime.now().format(TS);
            persist.addStep(inst.getId(), new SimPersistService.StepRecord(
                    res.stage(), "", path, res.httpStatus(), res.bizCode(), false, res.ms(), res.message()));
            persist.updateProgress(inst.getId(), inst.getStage(), res.message(), ctxJson(v));
            failed.increment();
            actions.add(action(inst.getStage(), v.patientName, false, res.message(),
                    res.bizCode(), res.httpStatus()));
            return;
        }

        // 复评不算阶段跃迁：仍停 WAITING，下一轮接诊
        String nextStage = res.skipped() ? inst.getStage() : res.stage();
        persist.addStep(inst.getId(), new SimPersistService.StepRecord(
                res.stage(), "", path, res.httpStatus(), res.bizCode(), true, res.ms(), res.message()));
        if (EmergencyActor.STAGE_OBSERVED.equals(nextStage)) {
            observed.increment();
        }
        if (isTerminal(nextStage)) {
            persist.finishInstance(inst.getId(), "SUCCESS", nextStage, null, null, ctxJson(v));
            countOutcome(nextStage);
        } else {
            persist.updateProgress(inst.getId(), nextStage, nextActionOf(nextStage), ctxJson(v));
        }
        actions.add(action(nextStage, v.patientName, true, res.message(), res.bizCode(), res.httpStatus()));
    }

    /**
     * ICU 收治指征：分诊 I/II 级 <b>且</b> 落的是危重症诊断，缺一不算。
     *
     * <p>早先口径是「I/II 级 或 25% 概率」，于是急性咽炎、踝关节扭伤这类 III 级轻症也能被骰子
     * 抽进重症医学科——真实三甲不会因为「分级中级」就把咽炎送 ICU，ICU 只收需要持续生命支持的患者。
     * 现在改为：I 级（随时有生命危险）直接进；II 级要命中 {@link #ICU_INDICATIONS} 之一；
     * III 级以下一律走普通病区。{@code icu-admit-ratio} 退化为总开关（&gt;0 才启用 ICU 分流）。
     */
    private boolean criticalForIcu(Visit v, BizSimProperties.Emergency cfg) {
        if (cfg.getIcuAdmitRatio() <= 0) {
            return false;
        }
        if (v.level <= 1) {
            return true;
        }
        if (v.level > 2 || v.diagnosis == null) {
            return false;
        }
        for (String key : ICU_INDICATIONS) {
            if (v.diagnosis.contains(key)) {
                return true;
            }
        }
        return false;
    }

    /** 急诊诊断里真正构成 ICU 收治指征的那几类（持续生命支持/器官功能不全/大创伤）。 */
    private static final java.util.List<String> ICU_INDICATIONS = java.util.List.of(
            "心力衰竭", "呼吸衰竭", "休克", "多发伤", "脑血管", "意识障碍",
            "脓毒症", "心肌梗死", "冠脉", "重症肺炎", "胰腺炎", "中毒", "脑出血");

    // ── 候诊兜底巡查 ────────────────────────────────────────

    /**
     * 候诊积压兜底：直接回读 HIS 当前候诊单，按号主医生认领接诊。
     *
     * <p>为什么不能只靠上面的推进：推进只认本进程的在途实例。进程一重启，在途实例被标成
     * INTERRUPTED/ABORTED，甚至根本没有实例，但 HIS 侧那张急诊单还候诊着，再没人点接诊——
     * 大厅就一直挂着超时候诊。这里换角度：不问仿真「我手上有哪些单」，直接问 HIS「还有谁在候诊」，
     * I/II 级优先、先来先办，登记时派给哪位医生就由哪位医生认领。
     *
     * <p>仍在候诊宽限期（{@code waitSeconds}）内的新单归在途实例推进，兜底不抢；夹具单跳过。
     */
    private void sweepWaiting(BizSimProperties.Emergency cfg, RolePool pool, List<Map<String, Object>> actions) {
        RoleSession any = pool.one("erdoctor");
        if (any == null) {
            return;
        }
        List<JsonNode> rows = actor.listWaiting(any.token());
        LocalDateTime now = LocalDateTime.now();

        List<JsonNode> waiting = new ArrayList<>();
        for (JsonNode row : rows) {
            long id = row.path("id").asLong(0);
            if (id <= 0 || isFixtureWaiting(row)) {
                if (id > 0) {
                    waitSkipped.increment();
                }
                continue;
            }
            // 列表接口理论上已按 status=1 过滤；HIS 侧进页面兜底收口/并发接诊后可能刚变状态，
            // 这里再认一次事实，避免拿旧快照去打接诊接口。
            if (row.path("emergencyStatus").asInt(1) != 1) {
                continue;
            }
            // 宽限期内的新单是在途实例自己的活，兜底不插手
            LocalDateTime entered = parseAnyTs(row.path("admissionTime").asText(""));
            if (entered != null && Duration.between(entered, now).toSeconds() < cfg.getWaitSeconds()) {
                continue;
            }
            waiting.add(row);
        }
        // 危重优先（I/II 级在上），同级先来先办，别让新单插队
        waiting.sort(Comparator.comparing((JsonNode r) -> r.path("triageLevel").asInt(3))
                .thenComparing(r -> r.path("admissionTime").asText("")));

        int limit = waitBootSwept ? Math.max(0, cfg.getWaitSweepPerRound()) : 60;
        int done = 0;
        for (JsonNode row : waiting) {
            if (done >= limit) {
                break;
            }
            long id = row.path("id").asLong(0);
            String no = row.path("emergencyNo").asText("");
            String name = row.path("patientName").asText("");
            long doctorId = row.path("doctorId").asLong(0);
            long deptId = row.path("deptId").asLong(cfg.getDeptId());
            int level = row.path("triageLevel").asInt(3);
            if (cooledWait("WAIT_ACCEPT@" + id)) {
                continue;
            }
            // HIS 接诊认号主：已派医生的单必须补登该医生本人，不能拿其他急诊医生硬抢；
            // 只有 doctorId 为空的待派单池才允许任意本科室急诊医生认领。
            RoleSession doctor;
            if (doctorId > 0) {
                doctor = pool.erDoctorByEmployeeId(doctorId);
                if (doctor == null) {
                    doctor = pool.loginErDoctorByEmployeeId(doctorId, deptId);
                }
                if (doctor == null) {
                    waitSkipped.increment();
                    markCoolWait("WAIT_ACCEPT@" + id, cfg.getCooldownMinutes());
                    actions.add(action(EmergencyActor.STAGE_WAITING, name, false,
                            "号主急诊医生账号暂不可登录，已冷却跳过，未用其他医生抢单", null, null));
                    continue;
                }
            } else {
                doctor = pool.oneForDept("erdoctor", deptId);
                if (doctor == null) {
                    actions.add(action(EmergencyActor.STAGE_WAITING, name, false, "缺急诊医生会话，跳过", null, null));
                    continue;
                }
            }
            StageResult res = actor.acceptById(doctor, id, no);
            done++;
            if (res.ok()) {
                waitAccepted.increment();
            } else {
                waitSkipped.increment();
                markCoolWait("WAIT_ACCEPT@" + id, cfg.getCooldownMinutes());
            }
            actions.add(action(EmergencyActor.STAGE_WAITING, name, res.ok(),
                    "候诊兜底接诊（" + EmergencyActor.levelLabel(level) + "）：" + res.message(),
                    res.bizCode(), res.httpStatus()));
            log.info("[急诊仿真] 候诊兜底 {} {} {} → {}", no, name, EmergencyActor.levelLabel(level), res.message());
        }
        waitBootSwept = true;
    }

    /** 候诊夹具甄别：患者缺失，或患者名是夹具命名，不代为接诊。 */
    private boolean isFixtureWaiting(JsonNode row) {
        long patientId = row.path("patientId").asLong(0);
        String name = row.path("patientName").asText("");
        if (patientId <= 0 || name.isBlank()) {
            return true;
        }
        return name.startsWith("P5") || name.startsWith("行标") || name.contains("夹具");
    }

    private boolean cooledWait(String key) {
        LocalDateTime until = waitCooldown.get(key);
        return until != null && until.isAfter(LocalDateTime.now());
    }

    private void markCoolWait(String key, int minutes) {
        waitCooldown.put(key, LocalDateTime.now().plusMinutes(Math.max(1, minutes)));
    }

    // ── 诊治中兜底巡查 ────────────────────────────────────────

    /**
     * 诊治中滞留兜底：接诊后卡在诊治中、超过滞留线仍无结论的遗弃单，按既有出口配比收尾。
     *
     * <p>和候诊、留观兜底同一思路：推进只认本进程在途实例。进程一重启，在途实例被标
     * INTERRUPTED/ABORTED，HIS 侧那张单还停在诊治中，再没人推它——就攒出一批挂了几十小时的
     * 滞留单。这里直接问 HIS「现在还有谁在诊治中」，超过 {@code treatStaleMinutes} 余量的才接管，
     * 正常在途实例在 {@code treatSeconds} 秒内就出结论，不会被抢。
     *
     * <p>出口配比与在途受理阶段一致：死亡 / 留观 / 转住院 / 离院；留观、转住院都要占床，
     * 取不到床一律退回离院，不留挂着。启动首轮全量扫，之后每轮按配额，失败冷却。
     */
    private void sweepTreating(BizSimProperties.Emergency cfg, RolePool pool, List<Map<String, Object>> actions) {
        if (cfg.getTreatStaleMinutes() <= 0) {
            return;
        }
        RoleSession any = pool.one("erdoctor");
        if (any == null) {
            return;
        }
        List<JsonNode> rows = actor.listTreating(any.token());
        LocalDateTime now = LocalDateTime.now();

        List<JsonNode> stale = new ArrayList<>();
        long maxMinutes = 0;
        for (JsonNode row : rows) {
            long id = row.path("id").asLong(0);
            if (id <= 0 || isFixtureWaiting(row)) {
                continue;
            }
            LocalDateTime diagnosed = parseAnyTs(row.path("diagnosisTime").asText(""));
            if (diagnosed == null) {
                diagnosed = parseAnyTs(row.path("admissionTime").asText(""));
            }
            if (diagnosed == null) {
                continue;
            }
            long mins = Duration.between(diagnosed, now).toMinutes();
            maxMinutes = Math.max(maxMinutes, mins);
            if (mins >= cfg.getTreatStaleMinutes()) {
                stale.add(row);
            }
        }
        // 卡得最久的先办，别让新单插队
        stale.sort(Comparator.comparing(r -> r.path("diagnosisTime").asText("")));

        int limit = treatingBootSwept ? Math.max(0, cfg.getTreatSweepPerRound()) : 60;
        int done = 0;
        int admittedN = 0;
        int observedN = 0;
        int dischargedN = 0;
        int diedN = 0;
        for (JsonNode row : stale) {
            if (done >= limit) {
                break;
            }
            long id = row.path("id").asLong(0);
            String no = row.path("emergencyNo").asText("");
            String name = row.path("patientName").asText("");
            long doctorId = row.path("doctorId").asLong(0);
            int level = row.path("triageLevel").asInt(3);
            String diagnosis = row.path("diagnosis").asText("");
            // 床位要按患者本人年龄/性别挑：这里以前传死 30 岁男性，81 岁老人被收进急诊儿科
            int ageYears = row.path("age").asInt(0);
            int gender = row.path("gender").asInt(0);
            if (cooledWait("TREAT_CLOSE@" + id)) {
                continue;
            }
            RoleSession doctor = pool.erDoctorByEmployeeId(doctorId);
            if (doctor == null) {
                doctor = pool.one("erdoctor");
            }
            if (doctor == null) {
                actions.add(action(EmergencyActor.STAGE_ACCEPTED, name, false, "缺急诊医生会话，跳过", null, null));
                continue;
            }

            double roll = SimRand.r().nextDouble();
            StageResult res;
            if (roll < cfg.getDeathRatio()) {
                res = actor.closeById(doctor, id, no, 6);
                if (res.ok()) {
                    diedN++;
                    died.increment();
                }
            } else if (roll < cfg.getDeathRatio() + cfg.getObserveRatio()) {
                res = actor.observeById(doctor, id, no, ageYears, gender);
                if (res.ok()) {
                    observedN++;
                    observed.increment();
                } else {
                    String why = res.message();
                    res = actor.closeById(doctor, id, no, 5);
                    res = res.ok()
                            ? StageResult.pass(res.stage(), why + "；改按离院办结：" + res.message(), null)
                            : res;
                    if (res.ok()) {
                        dischargedN++;
                        discharged.increment();
                    }
                }
            } else if (roll < cfg.getDeathRatio() + cfg.getObserveRatio() + cfg.getAdmitRatio()) {
                res = actor.admitById(doctor, id, no, diagnosis, ageYears, gender);
                if (res.ok()) {
                    admittedN++;
                    admitted.increment();
                } else {
                    String why = res.message();
                    res = actor.closeById(doctor, id, no, 5);
                    res = res.ok()
                            ? StageResult.pass(res.stage(), why + "；改按离院办结：" + res.message(), null)
                            : res;
                    if (res.ok()) {
                        dischargedN++;
                        discharged.increment();
                    }
                }
            } else {
                res = actor.closeById(doctor, id, no, 5);
                if (res.ok()) {
                    dischargedN++;
                    discharged.increment();
                }
            }

            done++;
            if (res.ok()) {
                treatingClosed.increment();
            } else {
                treatingSkipped.increment();
                markCoolWait("TREAT_CLOSE@" + id, cfg.getCooldownMinutes());
            }
            actions.add(action(EmergencyActor.STAGE_ACCEPTED, name, res.ok(),
                    "诊治滞留（" + EmergencyActor.levelLabel(level) + "）：" + res.message(),
                    res.bizCode(), res.httpStatus()));
            log.info("[急诊仿真] 诊治兜底 {} {} {} → {}", no, name, EmergencyActor.levelLabel(level), res.message());
        }
        treatingBootSwept = true;

        if (done > 0) {
            log.info("[急诊仿真] 诊治中兜底本轮办结 {} 条（诊治中 {}，滞留 {}，最长 {} 小时）",
                    done, rows.size(), stale.size(), Math.round(maxMinutes / 6.0) / 10.0);
        }
    }

    // ── 留观兜底巡查 ────────────────────────────────────────

    /**
     * 留观超时兜底：HIS 里还挂在观、又过了收尾线的单，直接给转归。
     *
     * <p>为什么不能只靠上面的推进：{@link #advanceOne} 只认本进程的在途实例，而留观是会「跨进程」的——
     * 进程一重启，在途实例被标成 INTERRUPTED，HIS 侧那张单还占着床，却再没有谁来推它。
     * 历史数据就是这么攒出来的：2026-12-15 实测 134 条在观，正好等于 133 条 INTERRUPTED/ABORTED
     * 加 1 条在跑的 OBSERVED，最长 90 小时，责任医师全是同一个人。
     *
     * <p>所以这里换了个角度：不问仿真侧「我手上还有哪些单」，直接问 HIS「现在还有谁在留观」，
     * 按留观时长排序，超线的按分诊级别给转归——危重收住院，其余离院。启动首轮全量扫，
     * 之后每轮按 {@code overdue-sweep-per-round} 配额，避免一次把 HIS 写爆。
     */
    private void sweepOverdue(BizSimProperties.Emergency cfg, RolePool pool, List<Map<String, Object>> actions) {
        if (cfg.getObserveOverdueMinutes() <= 0) {
            return;
        }
        RoleSession doctor = pool.one("erdoctor");
        if (doctor == null) {
            return;
        }
        List<JsonNode> rows = actor.listObservations(doctor.token());
        LocalDateTime now = LocalDateTime.now();

        List<JsonNode> overdue = new ArrayList<>();
        long maxMinutes = 0;
        for (JsonNode row : rows) {
            LocalDateTime start = parseAnyTs(row.path("observationStartTime").asText(""));
            if (start == null) {
                continue;
            }
            long mins = Duration.between(start, now).toMinutes();
            maxMinutes = Math.max(maxMinutes, mins);
            if (mins >= cfg.getObserveOverdueMinutes()) {
                overdue.add(row);
            }
        }
        // 先来的先办：卡得最久的单优先，别让新单插队
        overdue.sort(java.util.Comparator.comparing(r -> r.path("observationStartTime").asText("")));

        int limit = bootSwept ? Math.max(0, cfg.getOverdueSweepPerRound()) : 60;
        int done = 0;
        int admittedN = 0;
        int dischargedN = 0;
        int diedN = 0;
        for (JsonNode row : overdue) {
            if (done >= limit) {
                break;
            }
            long id = row.path("id").asLong(0);
            LocalDateTime start = parseAnyTs(row.path("observationStartTime").asText(""));
            if (id <= 0 || start == null) {
                continue;
            }
            String no = row.path("emergencyNo").asText("");
            String name = row.path("patientName").asText("");
            int level = row.path("triageLevel").asInt(3);
            long mins = Duration.between(start, now).toMinutes();
            boolean hardStop = mins >= cfg.getObserveHardStopMinutes();
            done++;

            StageResult res;
            if (cfg.getOverdueDeathRatio() > 0 && hardStop
                    && SimRand.r().nextDouble() < cfg.getOverdueDeathRatio()) {
                res = actor.closeById(doctor, id, no, 6);
                if (res.ok()) {
                    diedN++;
                    died.increment();
                }
            } else if (level <= 2 || SimRand.r().nextDouble() < cfg.getOverdueAdmitRatio()) {
                // I/II 级不论配比一律先试收住院；取不到床再改离院，不留挂着
                res = actor.admitById(doctor, id, no, row.path("diagnosis").asText(""),
                        row.path("age").asInt(0), row.path("gender").asInt(0));
                if (res.ok()) {
                    admittedN++;
                    admitted.increment();
                } else {
                    String why = res.message();
                    res = actor.closeById(doctor, id, no, 5);
                    res = res.ok()
                            ? StageResult.pass(res.stage(), why + "；改按离院办结：" + res.message(), null)
                            : res;
                    if (res.ok()) {
                        dischargedN++;
                        discharged.increment();
                    }
                }
            } else {
                res = actor.closeById(doctor, id, no, 5);
                if (res.ok()) {
                    dischargedN++;
                    discharged.increment();
                }
            }
            if (res.ok()) {
                overdueClosed.increment();
            } else {
                failed.increment();
            }
            actions.add(action(EmergencyActor.STAGE_OBSERVED, name, res.ok(),
                    "留观超时 " + hoursText(mins) + "（" + EmergencyActor.levelLabel(level) + "）：" + res.message(),
                    res.bizCode(), res.httpStatus()));
            log.info("[急诊仿真] 留观兜底 {} {} {} → {}", no, name, hoursText(mins), res.message());
        }
        bootSwept = true;

        Map<String, Object> watch = new LinkedHashMap<>();
        watch.put("inObserved", rows.size());
        watch.put("overdue", overdue.size());
        watch.put("maxHours", Math.round(maxMinutes / 6.0) / 10.0);
        watch.put("closedThisRound", done);
        watch.put("admitted", admittedN);
        watch.put("discharged", dischargedN);
        watch.put("died", diedN);
        watch.put("overdueMinutes", cfg.getObserveOverdueMinutes());
        watch.put("hardStopMinutes", cfg.getObserveHardStopMinutes());
        lastOverdue = watch;
        if (done > 0) {
            log.info("[急诊仿真] 留观兜底本轮办结 {} 条（在观 {}，超时 {}，最长 {} 小时）",
                    done, rows.size(), overdue.size(), watch.get("maxHours"));
        }
    }

    private static String hoursText(long minutes) {
        return minutes >= 60 ? String.format("%.1f 小时", minutes / 60.0) : minutes + " 分钟";
    }

    /** 时间可能来自 HIS 的 JSON（空格或 T 分隔都见过），两种都认。 */
    private static LocalDateTime parseAnyTs(String v) {
        LocalDateTime t = parseTs(v);
        if (t != null) {
            return t;
        }
        try {
            return v == null || v.isBlank() ? null : LocalDateTime.parse(v.trim());
        } catch (Exception e) {
            return null;
        }
    }

    // ── 一次性跑完整条（用于走查：登记 → 复评 → 接诊 → 结局） ──

    /**
     * 手动跑一位患者，把四个环节一口气走完。
     *
     * <p>和 {@link #sweep()} 的区别只是不等待：候诊、诊治的压缩时长在这里被跳过。
     * 用来确认「接口通不通、权限够不够、床位拿不拿得到」，正常造数仍由节拍器按节奏推进。
     */
    public synchronized Map<String, Object> once() {
        BizSimProperties.Emergency cfg = props.getEmergency();
        if (!cfg.isEnabled()) {
            return Map.of("code", 500, "message", "急诊动线未启用（emergency.enabled=false）");
        }
        RolePool pool = ensurePool();
        if (pool == null) {
            return Map.of("code", 500, "message", "岗位池未就绪（HIS 未启动或账号口令不对）");
        }

        int level = EmergencyActor.pickLevel(cfg.getLevel1Ratio(), cfg.getLevel2Ratio(), cfg.getLevel3Ratio());
        Visit v = new Visit();
        v.deptId = cfg.getDeptId();
        v.deptName = cfg.getDeptName();
        v.level = level;
        v.zone = EmergencyActor.zoneOf(level);
        v.chiefComplaint = EmergencyActor.chiefComplaintOf(level);
        v.diagnosis = EmergencyActor.diagnosisOf(v.chiefComplaint);
        v.greenChannel = EmergencyActor.greenChannelOf(v.chiefComplaint);
        v.vitalSigns = EmergencyActor.vitalsOf(level);
        v.consciousness = EmergencyActor.consciousnessOf(level);

        List<Map<String, Object>> steps = new ArrayList<>();
        Long instanceId = null;

        StageResult res = actor.register(v);
        steps.add(step("/emergency/register", res));
        if (!res.ok()) {
            return Map.of("code", 500, "message", res.message(), "steps", steps);
        }
        registered.increment();
        instanceId = persistContext(v, EmergencyActor.STAGE_WAITING, "候诊，等待接诊");
        appendStep(instanceId, res, "/emergency/register");

        // 复评：II 级以下按概率上调一级
        if (v.level > 1 && SimRand.r().nextDouble() < Math.max(0.4, cfg.getReevalRatio())) {
            res = actor.reevaluate(v);
            steps.add(step("/emergency/reevaluate", res));
            appendStep(instanceId, res, "/emergency/reevaluate");
            if (res.ok()) {
                reevaluated.increment();
            }
        }

        res = actor.accept(v);
        steps.add(step("/emergency/updateStatus", res));
        appendStep(instanceId, res, "/emergency/updateStatus");
        if (!res.ok()) {
            persist.finishInstance(instanceId, "FAILED", EmergencyActor.STAGE_WAITING, res.message(), null, ctxJson(v));
            return Map.of("code", 500, "message", res.message(), "steps", steps);
        }
        accepted.increment();

        double roll = SimRand.r().nextDouble();
        res = null;
        boolean critical = criticalForIcu(v, cfg);
        if (critical && actor.icuBedAvailable(props.getIcuWatch().getDeptId(), props.getIcuWatch().getMaxInIcu())) {
            res = actor.admitToIcu(v, props.getIcuWatch().getDeptId());
            if (!res.ok()) {
                log.warn("[急诊仿真] once 转 ICU 失败，回退普通出口：{}", res.message());
                res = null;
            }
        } else if (critical) {
            // 危重但 ICU 满床：转留观等床
            res = actor.observe(v);
            log.info("[急诊仿真] {} 危重但 ICU 满床，转留观等床", v.patientName);
        }
        if (res == null) {
            if (roll < cfg.getDeathRatio()) {
                res = actor.die(v);
            } else if (roll < cfg.getDeathRatio() + cfg.getObserveRatio()) {
                res = actor.observe(v);
            } else if (roll < cfg.getDeathRatio() + cfg.getObserveRatio() + cfg.getAdmitRatio()) {
                res = actor.admit(v);
            } else {
                res = actor.discharge(v);
            }
        }
        steps.add(step(res.stage(), res));
        appendStep(instanceId, res, res.stage());

        if (res.ok()) {
            if (EmergencyActor.STAGE_OBSERVED.equals(v.stage)) {
                observed.increment();
                // 留观不在这里等：交回状态机按时长决定转住院还是离院
                persist.updateProgress(instanceId, EmergencyActor.STAGE_OBSERVED,
                        "留观中，等待转住院或离院", ctxJson(v));
            } else {
                countOutcome(v.stage);
                persist.finishInstance(instanceId, "SUCCESS", v.stage, null, null, ctxJson(v));
            }
        } else {
            failed.increment();
            persist.finishInstance(instanceId, "FAILED", v.stage, res.message(), null, ctxJson(v));
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", res.ok() ? 200 : 500);
        out.put("message", res.ok() ? "急诊动线已走完：" + v.emergencyNo + " → " + v.stage : res.message());
        out.put("emergencyNo", v.emergencyNo);
        out.put("patientName", v.patientName);
        out.put("level", v.level);
        out.put("greenChannel", v.greenChannel);
        out.put("stage", v.stage);
        out.put("bedNo", v.bedNo);
        out.put("admissionId", v.admissionId);
        out.put("steps", steps);
        return out;
    }

    private Map<String, Object> step(String path, StageResult r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("path", path);
        m.put("stage", r.stage());
        m.put("ok", r.ok());
        m.put("skipped", r.skipped());
        m.put("httpStatus", r.httpStatus());
        m.put("bizCode", r.bizCode());
        m.put("ms", r.ms());
        m.put("message", r.message());
        return m;
    }

    // ── 看板 ────────────────────────────────────────────────

    /** 在诊仿真患者 + 本轮汇总 + HIS 侧急诊看板（只读）。 */
    public Map<String, Object> statusMap() {
        BizSimProperties.Emergency cfg = props.getEmergency();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", cfg.isEnabled());
        m.put("config", Map.of(
                "deptName", cfg.getDeptName(),
                "tickSeconds", cfg.getTickSeconds(),
                "maxInFlight", cfg.getMaxInFlight(),
                "waitSeconds", cfg.getWaitSeconds(),
                "treatSeconds", cfg.getTreatSeconds(),
                "observeMinutes", cfg.getObserveMinutes(),
                "observeOverdueMinutes", cfg.getObserveOverdueMinutes(),
                "observeHardStopMinutes", cfg.getObserveHardStopMinutes()));
        m.put("watch", lastWatch);

        List<Map<String, Object>> visits = new ArrayList<>();
        if (persist != null) {
            for (SimRunInstance inst : persist.listRunning(BIZ)) {
                Visit v = parseCtx(inst.getDetailJson());
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("instanceId", inst.getId());
                row.put("emergencyNo", v == null ? "" : v.emergencyNo);
                row.put("patientName", inst.getPatientName());
                row.put("level", v == null ? null : v.level);
                row.put("levelText", v == null ? "" : EmergencyActor.levelLabel(v.level));
                row.put("zone", v == null ? "" : v.zone);
                row.put("chiefComplaint", v == null ? "" : v.chiefComplaint);
                row.put("greenChannel", v == null ? "" : v.greenChannel);
                row.put("doctorName", v == null ? "" : v.doctorName);
                row.put("bedNo", v == null ? "" : v.bedNo);
                row.put("stage", inst.getStage());
                row.put("nextAction", inst.getNextAction());
                row.put("startTime", inst.getStartTime());
                if (v != null && v.registeredTime() != null) {
                    row.put("waitMinutes", Duration.between(v.registeredTime(), LocalDateTime.now()).toMinutes());
                }
                visits.add(row);
            }
        }
        m.put("visits", visits);
        m.put("inFlight", visits.size());
        m.put("observation", observationBoard(cfg));
        m.put("board", boardRows());
        return m;
    }

    /**
     * 留观滞留看板：直接回读 HIS 的在观单，按留观时长分档。
     *
     * <p>这是给「留观卡住」这件事本身做的观测面：总量、超时条数、最长滞留、谁卡得最久，
     * 只读展示，不在页面上放按钮——收尾由状态机和兜底巡查自己做。
     */
    private Map<String, Object> observationBoard(BizSimProperties.Emergency cfg) {
        Map<String, Object> out = new LinkedHashMap<>();
        // 看板可能比首轮巡检先被打开：这时 actor 还没装配好，返回空看板，不要在请求线程里去初始化岗位池
        RolePool pool = journey.pool();
        EmergencyActor arm = actor;
        RoleSession doctor = pool == null ? null : pool.one("erdoctor");
        if (arm == null || doctor == null) {
            out.put("total", 0);
            out.put("unavailable", "急诊动线尚未完成首轮巡检，稍后刷新");
            return out;
        }
        List<JsonNode> rows = arm.listObservations(doctor.token());
        LocalDateTime now = LocalDateTime.now();
        int b1 = 0, b2 = 0, b3 = 0, b4 = 0, b5 = 0;
        long maxMinutes = 0;
        List<Map<String, Object>> longest = new ArrayList<>();
        for (JsonNode row : rows) {
            LocalDateTime start = parseAnyTs(row.path("observationStartTime").asText(""));
            long mins = start == null ? 0 : Duration.between(start, now).toMinutes();
            maxMinutes = Math.max(maxMinutes, mins);
            if (mins < 24 * 60) {
                b1++;
            } else if (mins < 48 * 60) {
                b2++;
            } else if (mins < 72 * 60) {
                b3++;
            } else if (mins < 120 * 60) {
                b4++;
            } else {
                b5++;
            }
            Map<String, Object> row2 = new LinkedHashMap<>();
            row2.put("emergencyNo", row.path("emergencyNo").asText(""));
            row2.put("patientName", row.path("patientName").asText(""));
            row2.put("triageLevel", row.path("triageLevel").asInt(0));
            row2.put("triageLevelText", EmergencyActor.levelLabel(row.path("triageLevel").asInt(0)));
            row2.put("doctorName", row.path("doctorName").asText(""));
            row2.put("bed", row.path("observationBed").asText(""));
            row2.put("startTime", row.path("observationStartTime").asText(""));
            row2.put("hours", Math.round(mins / 6.0) / 10.0);
            row2.put("overdue", mins >= cfg.getObserveOverdueMinutes());
            longest.add(row2);
        }
        longest.sort((a, b) -> Double.compare((double) b.get("hours"), (double) a.get("hours")));
        out.put("total", rows.size());
        out.put("overdue", (int) longest.stream().filter(r -> Boolean.TRUE.equals(r.get("overdue"))).count());
        out.put("maxHours", Math.round(maxMinutes / 6.0) / 10.0);
        out.put("overdueMinutes", cfg.getObserveOverdueMinutes());
        out.put("hardStopMinutes", cfg.getObserveHardStopMinutes());
        out.put("buckets", Map.of("lt24", b1, "h24to48", b2, "h48to72", b3, "h72to120", b4, "gt120", b5));
        out.put("longest", longest.subList(0, Math.min(8, longest.size())));
        out.put("lastRound", lastOverdue);
        return out;
    }

    /** HIS 急诊看板：直接回读，展示的是 HIS 真实状态，不是仿真侧缓存。 */
    private List<Map<String, Object>> boardRows() {
        List<Map<String, Object>> rows = new ArrayList<>();
        RolePool pool = journey.pool();
        RoleSession triage = pool == null ? null : pool.one("ertriage");
        if (triage == null) {
            return rows;
        }
        ObjectNodeBuilder q = new ObjectNodeBuilder(http);
        q.put("pageNum", 1);
        q.put("pageSize", 30);
        CallResult r = http.post("/emergency/list", triage.token(), q.toString());
        if (r.bizCode() != 200) {
            return rows;
        }
        for (JsonNode row : r.data().path("records")) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("emergencyNo", row.path("emergencyNo").asText(""));
            m.put("patientName", row.path("patientName").asText(""));
            m.put("gender", row.path("gender").asInt(1));
            m.put("age", row.path("age").asInt(0));
            m.put("triageLevel", row.path("triageLevel").asInt(0));
            m.put("triageLevelText", EmergencyActor.levelLabel(row.path("triageLevel").asInt(0)));
            m.put("zone", row.path("zone").asText(""));
            m.put("chiefComplaint", row.path("chiefComplaint").asText(""));
            m.put("greenChannel", row.path("greenChannel").asText("无"));
            m.put("doctorName", row.path("doctorName").asText(""));
            m.put("emergencyStatus", row.path("emergencyStatus").asInt(0));
            m.put("mewsScore", row.path("mewsScore").asInt(0));
            m.put("waitMinutes", row.path("waitMinutes").asLong(0));
            m.put("overdueText", row.path("overdueText").asText(""));
            m.put("observationBed", row.path("observationBed").asText(""));
            m.put("admissionTime", row.path("admissionTime").asText(""));
            rows.add(m);
        }
        return rows;
    }

    // ── 装配与小工具 ────────────────────────────────────────

    private RolePool ensurePool() {
        RolePool pool = journey.pool();
        if (pool == null || pool.one("ertriage") == null || pool.one("erdoctor") == null) {
            journey.init(true);
            pool = journey.pool();
        }
        if (pool == null || pool.one("ertriage") == null || pool.one("erdoctor") == null) {
            return null;
        }
        if (actor == null) {
            actor = new EmergencyActor(http, pool);
        }
        return pool;
    }

    private Long persistContext(Visit v, String stage, String nextAction) {
        if (persist == null) {
            return null;
        }
        try {
            String idem = BIZ + ":" + v.patientId + ":" + v.emergencyNo;
            return persist.startInstance(new SimPersistService.InstanceCreate(
                    BIZ, v.patientName + " / " + EmergencyActor.levelLabel(v.level),
                    v.patientId, v.patientName, v.deptId, v.deptName, v.doctorName,
                    v.emergencyNo, stage, nextAction, idem, ctxJson(v)));
        } catch (Exception e) {
            log.warn("[simlab-persist] 急诊实例落库失败: {}", e.getMessage());
            return null;
        }
    }

    private void appendStep(Long instanceId, StageResult res, String path) {
        if (instanceId == null || res == null) {
            return;
        }
        persist.addStep(instanceId, new SimPersistService.StepRecord(
                res.stage(), "", path, res.httpStatus(), res.bizCode(), res.ok(), res.ms(), res.message()));
    }

    private void countOutcome(String stage) {
        switch (stage) {
            case EmergencyActor.STAGE_OBSERVED -> observed.increment();
            case EmergencyActor.STAGE_ADMITTED -> admitted.increment();
            case EmergencyActor.STAGE_DISCHARGED -> discharged.increment();
            case EmergencyActor.STAGE_DEAD -> died.increment();
            default -> { }
        }
    }

    private static boolean isTerminal(String stage) {
        return EmergencyActor.STAGE_DISCHARGED.equals(stage)
                || EmergencyActor.STAGE_ADMITTED.equals(stage)
                || EmergencyActor.STAGE_DEAD.equals(stage);
    }

    private String nextActionOf(String stage) {
        return switch (stage) {
            case EmergencyActor.STAGE_WAITING -> "候诊，等待接诊";
            case EmergencyActor.STAGE_ACCEPTED -> "诊治中，等待处置结论";
            case EmergencyActor.STAGE_OBSERVED -> "留观中，等待转住院或离院";
            default -> "待推进";
        };
    }

    /** 阶段先后次序：用来判断 HIS 的状态是否已经走到本地前面（只前移，不回退）。 */
    private static int stageRank(String stage) {
        if (stage == null) {
            return 0;
        }
        return switch (stage) {
            case EmergencyActor.STAGE_WAITING -> 1;
            case EmergencyActor.STAGE_ACCEPTED -> 2;
            case EmergencyActor.STAGE_OBSERVED -> 3;
            case EmergencyActor.STAGE_ADMITTED -> 4;
            case EmergencyActor.STAGE_DISCHARGED -> 5;
            case EmergencyActor.STAGE_DEAD -> 6;
            default -> 0;
        };
    }

    private static String stageText(String stage) {
        if (stage == null) {
            return "未知";
        }
        return switch (stage) {
            case EmergencyActor.STAGE_WAITING -> "候诊";
            case EmergencyActor.STAGE_ACCEPTED -> "诊治中";
            case EmergencyActor.STAGE_OBSERVED -> "留观";
            case EmergencyActor.STAGE_ADMITTED -> "转住院";
            case EmergencyActor.STAGE_DISCHARGED -> "离院";
            case EmergencyActor.STAGE_DEAD -> "死亡";
            default -> stage;
        };
    }

    private Visit parseCtx(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(json, Visit.class);
        } catch (Exception e) {
            log.debug("急诊上下文反序列化失败: {}", e.getMessage());
            return null;
        }
    }

    private String ctxJson(Visit v) {
        try {
            return objectMapper.writeValueAsString(v);
        } catch (Exception e) {
            return null;
        }
    }

    private static Map<String, Object> action(String stage, String patient, boolean ok,
                                              String message, Integer bizCode, Integer httpStatus) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("stage", stage);
        m.put("patientName", patient);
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

    /** 小工具：创建 ObjectNode 又不想在服务里到处写 http.mapper()。 */
    private static final class ObjectNodeBuilder {
        private final com.fasterxml.jackson.databind.node.ObjectNode node;

        private ObjectNodeBuilder(JsonHttp http) {
            this.node = http.mapper().createObjectNode();
        }

        private ObjectNodeBuilder put(String k, int v) {
            node.put(k, v);
            return this;
        }

        @Override
        public String toString() {
            return node.toString();
        }
    }
}