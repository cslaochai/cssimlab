package com.cs.simlab.web;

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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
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

    /** 最近一轮巡检汇总，看板只读展示。 */
    private volatile Map<String, Object> lastWatch = Map.of();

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

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("inFlight", running.size());
        m.put("registered", registered.sum());
        m.put("reevaluated", reevaluated.sum());
        m.put("accepted", accepted.sum());
        m.put("observed", observed.sum());
        m.put("admitted", admitted.sum());
        m.put("discharged", discharged.sum());
        m.put("died", died.sum());
        m.put("failed", failed.sum());
        m.put("reconciled", reconciled.sum());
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
                        && ThreadLocalRandom.current().nextDouble() < cfg.getReevalRatio()) {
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
                double roll = ThreadLocalRandom.current().nextDouble();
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
            case EmergencyActor.STAGE_OBSERVED -> {
                LocalDateTime observedAt = v.observedTime();
                long inObs = observedAt == null ? Long.MAX_VALUE
                        : Duration.between(observedAt, LocalDateTime.now()).toMinutes();
                if (inObs < cfg.getObserveMinutes()) {
                    actions.add(action(stage, v.patientName, true,
                            "留观中（已 " + inObs + " 分钟 / " + cfg.getObserveMinutes() + " 分钟）", null, null));
                    return;
                }
                if (ThreadLocalRandom.current().nextDouble() < 0.6) {
                    res = actor.admit(v);
                    path = "/emergency/admit";
                } else {
                    res = actor.discharge(v);
                    path = "/emergency/updateStatus";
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
        if (v.level > 1 && ThreadLocalRandom.current().nextDouble() < Math.max(0.4, cfg.getReevalRatio())) {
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

        double roll = ThreadLocalRandom.current().nextDouble();
        if (roll < cfg.getDeathRatio()) {
            res = actor.die(v);
        } else if (roll < cfg.getDeathRatio() + cfg.getObserveRatio()) {
            res = actor.observe(v);
        } else if (roll < cfg.getDeathRatio() + cfg.getObserveRatio() + cfg.getAdmitRatio()) {
            res = actor.admit(v);
        } else {
            res = actor.discharge(v);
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
                "observeMinutes", cfg.getObserveMinutes()));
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
        m.put("board", boardRows());
        return m;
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