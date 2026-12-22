package com.cs.simlab.web;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.biz.journey.InfusionProgressSink;
import com.cs.simlab.biz.journey.InfusionRunner;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.cs.simlab.persist.SimPersistService;
import com.cs.simlab.persist.entity.SimRunInstance;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.LongAdder;

/**
 * 门诊输液室（M10）常驻仿真：输液室不像挂号那样「点一下就完」，它是一条持续在院的流。
 *
 * <p>调度器按到院间隔收人（隔几分钟一个），先看输液室还有没有空座——满了就不再收，
 * 避免在内存里堆一堆「已经建了档但永远坐不下」的假患者；收下的人各自一条虚拟线程，
 * 真的等 1~3 小时输完、巡视、拔针、打卡、缴费。所有时间口径由 {@code cs-sim.infusion} 配。
 */
@Component
public class InfusionService {

    private static final Logger log = LoggerFactory.getLogger(InfusionService.class);
    private static final DateTimeFormatter HHMM = DateTimeFormatter.ofPattern("HH:mm:ss");

    private final BizSimProperties props;
    private final JourneyService journey;
    private final JsonHttp http;
    private final SimPersistService persist;
    private final SimTickScheduler ticker;
    /** 固定种子：到院间隔与输注时长的抖动可复现。 */
    private final java.util.Random random;

    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private volatile boolean running;
    private volatile Instant startedAt;
    private volatile Instant stopSchedulingAt;
    /** 最近一次看板里的座位总数（判断「满座不再收人」） */
    private volatile int seatTotal;
    private volatile int seatFree;

    private final LongAdder arrivals = new LongAdder();
    private final LongAdder skippedFull = new LongAdder();
    private final LongAdder completed = new LongAdder();
    private final LongAdder cancelled = new LongAdder();
    private final LongAdder skinPositive = new LongAdder();
    private final LongAdder aborted = new LongAdder();
    private final LongAdder rounds = new LongAdder();
    private final LongAdder charged = new LongAdder();
    private final LongAdder paid = new LongAdder();
    private final LongAdder failed = new LongAdder();
    private final LongAdder active = new LongAdder();

    private final List<Map<String, Object>> recent = new CopyOnWriteArrayList<>();
    private final List<Map<String, Object>> failures = new CopyOnWriteArrayList<>();
    private volatile String boardError = "";
    /** 本进程正在跑的输液号：断点续跑扫描时跳过，避免同一个患者被两个线程同时推巡视。 */
    private final Set<String> activeNos = ConcurrentHashMap.newKeySet();

    /**
     * 手动同步跑（{@code POST /api/sim/infusion/once}，演示/验收用）期间的独占标志。
     *
     * <p>once 是「同一个请求线程从头跑到尾」的同步链路，它登记的输液单在跑完之前也在
     * {@code persist.listRunning("INFUSION")} 里。断点续跑节拍若此时插手，同一条输液单会被两条线程
     * 同时推巡视、同时发「结束输注」，后到的那条必然报「输液单不在输注中（可能刚被结束/取消）」，
     * 在看板上留下一条假的失败记录。once 全流程独占，续跑节拍让路即可。
     */
    private final java.util.concurrent.atomic.AtomicBoolean manualBusy =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    public InfusionService(BizSimProperties props, JourneyService journey, SimPersistService persist,
                           SimTickScheduler ticker) {
        this.props = props;
        this.journey = journey;
        this.http = new JsonHttp(props.getBaseUrl());
        this.persist = persist;
        this.ticker = ticker;
        this.random = new java.util.Random(props.getSeed() == 0 ? System.nanoTime() : props.getSeed() ^ 0x1F3D5B79L);
    }

    @PostConstruct
    public void init() {
        // 断点续跑节拍：进程重启后认出库里还挂在「输注中/巡视」阶段的输液实例，用检查点字段接着走
        ticker.registerAdaptive("infusion-resume", 45, 60, this::resumeTick);
    }

    /**
     * 断点续跑一轮：扫 RUNNING 的 INFUSION 实例，带 ck 检查点且未被本进程接管的，
     * 交给虚拟线程从时间戳断点继续（停机期间错过的巡视不补做）。
     */
    private long resumeTick() {
        if (persist == null || manualBusy.get()) {
            return 60;
        }
        try {
            for (SimRunInstance inst : persist.listRunning("INFUSION")) {
                String refNo = inst.getRefNo() == null ? "" : inst.getRefNo();
                if (!refNo.isBlank() && activeNos.contains(refNo)) {
                    continue;
                }
                if (inst.getDetailJson() == null || !inst.getDetailJson().contains("ckInfusionStartAt")) {
                    continue;
                }
                Map<String, Object> data;
                try {
                    data = http.mapper().readValue(inst.getDetailJson(),
                            new TypeReference<LinkedHashMap<String, Object>>() {});
                } catch (Exception e) {
                    continue;
                }
                if (truthy(data.get("ckFinished"))) {
                    continue;
                }
                String key = refNo.isBlank() ? "inst-" + inst.getId() : refNo;
                if (!activeNos.add(key)) {
                    continue;
                }
                log.info("输液断点续跑：认出实例 {}（输液号 {}，已巡视 {}/{}）", inst.getId(), refNo,
                        data.get("ckDoneRounds"), data.get("ckRounds"));
                workers.submit(() -> {
                    active.increment();
                    try {
                        InfusionRunner runner = new InfusionRunner(props, http, journey.masterData(), journey.pool());
                        runner.setSink(newPersistSink());
                        record(runner.resume(data, newPersistSink()));
                    } catch (Exception e) {
                        failed.increment();
                        addFailure(String.valueOf(data.getOrDefault("patientName", "-")), "断点续跑异常",
                                e.getClass().getSimpleName() + ": " + e.getMessage());
                        log.warn("输液断点续跑异常：{}", e.getMessage());
                    } finally {
                        active.decrement();
                        activeNos.remove(key);
                    }
                });
            }
        } catch (Exception e) {
            log.debug("输液断点续跑扫描异常：{}", e.getMessage());
        }
        return 60;
    }

    private static boolean truthy(Object v) {
        if (v instanceof Boolean b) {
            return b;
        }
        return v != null && ("true".equalsIgnoreCase(v.toString()) || "1".equals(v.toString()));
    }

    // ── 生命周期 ────────────────────────────────────────────

    /** 手动跑一位患者（演示/验收用）：同步返回整条轨迹，不等调度器。 */
    public synchronized Map<String, Object> once(boolean skinTest, int durationMinutes, boolean withTreatment) {
        ensureInit();
        BizSimProperties.Infusion cfg = props.getInfusion();
        int minutes = durationMinutes > 0 ? durationMinutes : Math.max(1, cfg.getDurationMinMinutes());
        InfusionRunner runner = new InfusionRunner(props, http, journey.masterData(), journey.pool());
        runner.setSink(newPersistSink());
        InfusionRunner.Run run;
        manualBusy.set(true);
        try {
            run = runner.run(skinTest, minutes, withTreatment);
        } finally {
            manualBusy.set(false);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", run.success());
        out.put("stage", run.stage());
        out.put("reason", run.reason());
        out.put("data", run.data());
        out.put("steps", run.steps().stream().map(s -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("step", s.step());
            m.put("ok", s.ok());
            m.put("code", s.code());
            if (!s.ok()) {
                m.put("message", s.message());
            }
            m.put("ms", s.ms());
            return m;
        }).toList());
        record(run);
        return out;
    }

    public synchronized Map<String, Object> start(int minutes) {
        if (running) {
            return status();
        }
        ensureInit();
        BizSimProperties.Infusion cfg = props.getInfusion();
        running = true;
        startedAt = Instant.now();
        stopSchedulingAt = minutes > 0 ? Instant.now().plus(Duration.ofMinutes(minutes)) : null;
        // 到院节拍登记到统一节拍器，不再单独起一条常驻线程；下一轮到院时间由本轮返回值决定
        ticker.registerAdaptive("infusion-arrival", 0, 30, this::arrivalTick);
        log.info("门诊输液仿真启动：到院 {}-{}s、输液 {}-{}min、倍速 {}、座位 {}（空 {}）",
                cfg.getArrivalMinSeconds(), cfg.getArrivalMaxSeconds(),
                cfg.getDurationMinMinutes(), cfg.getDurationMaxMinutes(), cfg.getTimeScale(),
                seatTotal, seatFree);
        return status();
    }

    public synchronized Map<String, Object> stop() {
        running = false;
        ticker.cancel("infusion-arrival");
        log.info("门诊输液仿真停止收人（已在输液的患者继续走完，不打断在院过程）");
        return status();
    }

    private void ensureInit() {
        // HIS 不在线时 init 会「成功」但岗位池是空的；只判 pool!=null 会把这种半初始化当成就绪，
        // 后面每一次都报「缺收费员」。这里按实际岗位判断，缺了强制重建一次。
        boolean missing = journey.pool() == null || journey.masterData() == null
                || journey.pool().one("cashier") == null || journey.pool().one("infusionnurse") == null;
        if (missing) {
            log.info("门诊输液首次启动，先初始化岗位与号源池");
            journey.init(true);
        }
    }

    /**
     * 到院节拍：每一轮最多收一位患者，返回距下一轮到院的秒数（&lt;=0 表示收口）。
     * 营业时间外 60 秒后重看、满座 30 秒后重看、正常情况回到院间隔。
     */
    private long arrivalTick() {
        BizSimProperties.Infusion cfg = props.getInfusion();
        if (!running) {
            return -1;
        }
        if (stopSchedulingAt != null && Instant.now().isAfter(stopSchedulingAt)) {
            log.info("门诊输液仿真到达设定时长，停止收人");
            running = false;
            return -1;
        }
        if (!inBusinessHours(cfg)) {
            return 60;
        }
        // 满座就不收：真实输液室没座时患者在走廊等，这里不造「永远坐不下」的患者
        refreshSeatSnapshot();
        if (seatTotal > 0 && seatFree <= 0) {
            skippedFull.increment();
            return 30;
        }
        arrivals.increment();
        workers.submit(this::runOne);
        double scale = Math.max(0.5, cfg.getTimeScale());
        int min = Math.max(10, (int) (cfg.getArrivalMinSeconds() / scale));
        int max = Math.max(min, (int) (cfg.getArrivalMaxSeconds() / scale));
        return random.nextInt(min, max + 1);
    }

    private void runOne() {
        active.increment();
        BizSimProperties.Infusion cfg = props.getInfusion();
        int duration = random.nextInt(
                Math.min(cfg.getDurationMinMinutes(), cfg.getDurationMaxMinutes()),
                Math.max(cfg.getDurationMinMinutes(), cfg.getDurationMaxMinutes()) + 1);
        try {
            InfusionRunner runner = new InfusionRunner(props, http, journey.masterData(), journey.pool());
            runner.setSink(newPersistSink());
            InfusionRunner.Run run = runner.run(false, duration, cfg.isWithTreatment());
            record(run);
        } catch (Exception e) {
            failed.increment();
            addFailure("-", "运行异常", e.getClass().getSimpleName() + ": " + e.getMessage());
            log.warn("门诊输液患者运行异常：{}", e.getMessage());
        } finally {
            active.decrement();
        }
    }

    private void record(InfusionRunner.Run run) {
        Map<String, Object> data = run.data();
        String status = String.valueOf(data.getOrDefault("status", "未知"));
        if (run.success()) {
            if (status.contains("已完成")) {
                completed.increment();
            } else if (status.contains("皮试阳性") || status.contains("取消")) {
                cancelled.increment();
            }
            if ("阳性".equals(data.get("skinTestResult"))) {
                skinPositive.increment();
            }
            if (Boolean.TRUE.equals(data.get("treatmentCharged"))) {
                charged.increment();
            }
            Object r = data.get("rounds");
            if (r instanceof Number n) {
                rounds.add(n.longValue());
            }
            for (InfusionRunner.Step s : run.steps()) {
                if (s.ok() && s.step().startsWith("缴")) {
                    paid.increment();
                }
            }
        } else {
            aborted.increment();
        }
        // 失败步骤单独记：输液完成了但治疗费没记上，是「流程跑通、链路没通」，要看得到
        for (InfusionRunner.Step s : run.steps()) {
            if (!s.ok()) {
                failed.increment();
                addFailure(String.valueOf(data.getOrDefault("patientName", "-")), s.step(), s.message());
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("at", HHMM.format(LocalTime.now()));
        m.put("patient", data.getOrDefault("patientName", "-"));
        m.put("age", data.get("age"));
        m.put("seat", data.getOrDefault("seatNo", "-"));
        m.put("infusionNo", data.getOrDefault("infusionNo", "-"));
        m.put("status", status);
        m.put("drip", data.get("drugSummary"));
        m.put("durationSec", data.get("durationSec"));
        m.put("rounds", data.get("rounds"));
        m.put("treatmentCharged", data.get("treatmentCharged"));
        m.put("success", run.success());
        if (!run.success() && run.reason() != null && !run.reason().isBlank()) {
            m.put("reason", run.reason());
        }
        recent.add(0, m);
        while (recent.size() > 40) {
            recent.remove(recent.size() - 1);
        }
        persistRun(run, data, status);
        activeNos.remove(String.valueOf(data.getOrDefault("infusionNo", "")));
    }

    /**
     * 输液过程进度留痕回调：入座/皮试/输注/巡视/换水提醒/结束各阶段实时落库，
     * 实例由回调首次推进时创建，后续只更新进度与追加环节事件。
     */
    private InfusionProgressSink newPersistSink() {
        java.util.concurrent.atomic.AtomicReference<Long> instId = new java.util.concurrent.atomic.AtomicReference<>();
        return (stage, nextAction, data, step) -> {
            if (persist == null) {
                return;
            }
            try {
                String patient = String.valueOf(data.getOrDefault("patientName", "-"));
                String infusionNo = String.valueOf(data.getOrDefault("infusionNo", ""));
                if (!infusionNo.isBlank()) {
                    activeNos.add(infusionNo);
                }
                String idem = "INFUSION:" + (infusionNo.isBlank() ? patient : infusionNo);
                String detailJson = http.mapper().writeValueAsString(data);
                Long id = instId.get();
                if (id == null) {
                    id = persist.startInstance(new SimPersistService.InstanceCreate(
                            "INFUSION", patient, null, patient, null, "门诊输液室", null,
                            infusionNo, stage, nextAction, idem, detailJson));
                    instId.set(id);
                } else {
                    persist.updateProgress(id, stage, nextAction, detailJson);
                }
                if (step != null) {
                    persist.addStep(id, new SimPersistService.StepRecord(step.step(), "护士", null, null,
                            step.code(), step.ok(), step.ms(), step.message()));
                }
            } catch (Exception e) {
                log.warn("[simlab-persist] 输液进度留痕失败: {}", e.getMessage());
            }
        };
    }

    /** 一位输液患者收尾：把回调建好的实例置为终态并计当日聚合；早期失败则兜底补建。 */
    private void persistRun(InfusionRunner.Run run, Map<String, Object> data, String status) {
        if (persist == null) {
            return;
        }
        try {
            String patient = String.valueOf(data.getOrDefault("patientName", "-"));
            String infusionNo = String.valueOf(data.getOrDefault("infusionNo", ""));
            String detailJson = http.mapper().writeValueAsString(data);

            String endStatus;
            if (run.success()) {
                endStatus = (status.contains("皮试阳性") || status.contains("取消")) ? "CANCELLED" : "SUCCESS";
            } else {
                endStatus = "ABORTED";
            }
            Object dur = data.get("durationSec");
            Integer totalSec = dur instanceof Number n ? n.intValue() : null;

            Long instanceId = null;
            if (!infusionNo.isBlank()) {
                var row = persist.findByRefNo("INFUSION", infusionNo);
                if (row != null) {
                    instanceId = row.getId();
                }
            }
            if (instanceId == null) {
                // 建档/入座前就失败，进度回调没建上实例：兜底补一条直接结束
                String idem = "INFUSION:" + (infusionNo.isBlank() ? patient : infusionNo);
                instanceId = persist.startInstance(new SimPersistService.InstanceCreate(
                        "INFUSION", patient, null, patient, null, "门诊输液室", null,
                        infusionNo, run.stage(), null, idem, detailJson));
                java.util.List<SimPersistService.StepRecord> steps = new java.util.ArrayList<>();
                long totalMs = 0;
                for (InfusionRunner.Step s : run.steps()) {
                    steps.add(new SimPersistService.StepRecord(s.step(), "护士", null, null,
                            s.code(), s.ok(), s.ms(), s.message()));
                    totalMs += s.ms();
                }
                persist.appendSteps(instanceId, steps);
                if (totalSec == null) {
                    totalSec = (int) (totalMs / 1000);
                }
            }
            persist.finishInstance(instanceId, endStatus, run.stage(), run.reason(), totalSec, detailJson);
            persist.bumpDaily("INFUSION", "total", 1, null);
            persist.bumpDaily("INFUSION", switch (endStatus) {
                case "SUCCESS" -> "ok";
                case "CANCELLED" -> "cancelled";
                default -> "aborted";
            }, 1, null);
        } catch (Exception e) {
            log.warn("[simlab-persist] 输液实例收尾留痕失败: {}", e.getMessage());
        }
    }

    private void addFailure(String patient, String step, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("at", HHMM.format(LocalTime.now()));
        m.put("patient", patient);
        m.put("step", step);
        m.put("message", message == null ? "" : message);
        failures.add(0, m);
        while (failures.size() > 30) {
            failures.remove(failures.size() - 1);
        }
    }

    // ── 看板 ────────────────────────────────────────────────

    public Map<String, Object> status() {
        BizSimProperties.Infusion cfg = props.getInfusion();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("running", running);
        m.put("uptimeSec", startedAt == null ? 0
                : Duration.between(startedAt, Instant.now()).getSeconds());
        m.put("remainingSec", stopSchedulingAt == null ? -1
                : Math.max(0, Duration.between(Instant.now(), stopSchedulingAt).getSeconds()));
        m.put("activePatients", active.sum());
        Map<String, Object> conf = new LinkedHashMap<>();
        conf.put("arrivalSeconds", cfg.getArrivalMinSeconds() + "-" + cfg.getArrivalMaxSeconds());
        conf.put("durationMinutes", cfg.getDurationMinMinutes() + "-" + cfg.getDurationMaxMinutes());
        conf.put("timeScale", cfg.getTimeScale());
        conf.put("roundMinutes", cfg.getRoundMinMinutes() + "-" + cfg.getRoundMaxMinutes());
        conf.put("skinTestRatio", cfg.getSkinTestRatio());
        conf.put("withTreatment", cfg.isWithTreatment());
        conf.put("business", cfg.getBusinessStart() + "-" + cfg.getBusinessEnd());
        conf.put("nurseDeptId", cfg.getNurseDeptId());
        m.put("config", conf);
        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("arrivals", arrivals.sum());
        metrics.put("skippedFull", skippedFull.sum());
        metrics.put("completed", completed.sum());
        metrics.put("cancelled", cancelled.sum());
        metrics.put("skinPositive", skinPositive.sum());
        metrics.put("aborted", aborted.sum());
        metrics.put("rounds", rounds.sum());
        metrics.put("treatmentCharged", charged.sum());
        metrics.put("payments", paid.sum());
        metrics.put("failures", failed.sum());
        m.put("metrics", metrics);
        m.put("room", roomSnapshot());
        m.put("patients", List.copyOf(recent));
        m.put("failures", List.copyOf(failures));
        m.put("boardError", boardError);
        return m;
    }

    /** 输液室实时占用（HIS 看板口径），顺带刷新座位快照给调度器用。 */
    public Map<String, Object> roomSnapshot() {
        Map<String, Object> out = new LinkedHashMap<>();
        if (journey.pool() == null) {
            out.put("error", "岗位未初始化");
            return out;
        }
        var nurse = nurseSession();
        if (nurse == null) {
            out.put("error", "缺门诊输液护士岗位（10056）");
            return out;
        }
        CallResult r = http.get("/medicaltech/infusionRoom/board", nurse.token());
        if (r.bizCode() != 200) {
            boardError = r.bizCode() + " " + r.message();
            out.put("error", boardError);
            return out;
        }
        boardError = "";
        JsonNode d = r.data();
        int total = 0, free = 0, occupied = 0, disabled = 0;
        JsonNode seats = d.path("seats");
        if (seats.isArray()) {
            for (JsonNode s : seats) {
                total++;
                int st = s.path("seatStatus").asInt(0);
                if (st == 1) free++;
                else if (st == 2) occupied++;
                else disabled++;
            }
        }
        seatTotal = total;
        seatFree = free;
        out.put("total", total);
        out.put("free", free);
        out.put("occupied", occupied);
        out.put("disabled", disabled);
        out.put("pendingSkinTest", d.path("pendingTest").asInt(0));
        out.put("waiting", d.path("waiting").asInt(0));
        out.put("infusing", d.path("infusing").asInt(0));
        out.put("finished", d.path("finished").asInt(0));
        out.put("cancelled", d.path("cancelled").asInt(0));
        return out;
    }

    private void refreshSeatSnapshot() {
        try {
            roomSnapshot();
        } catch (Exception e) {
            log.debug("刷新输液室占用失败：{}", e.getMessage());
        }
    }

    private com.cs.simlab.biz.journey.RoleSession nurseSession() {
        // 门诊输液护士(10056，岗位挂在门诊输液室 19580114)：medtech:infusion:* 归它（sql610 重建 46/10056）
        var infusionNurse = journey.pool().one("infusionnurse");
        if (infusionNurse != null) {
            return infusionNurse;
        }
        // 兜底：旧口径的住院护士(10014)，仅当 HIS 仍给它授了输液站权限时可用
        return journey.pool().one("nurse");
    }

    private boolean inBusinessHours(BizSimProperties.Infusion cfg) {
        LocalTime now = LocalTime.now();
        LocalTime from = LocalTime.parse(cfg.getBusinessStart());
        LocalTime to = LocalTime.parse(cfg.getBusinessEnd());
        return !now.isBefore(from) && !now.isAfter(to);
    }
}
