package com.cs.simlab.web;

import com.cs.simlab.biz.auth.AuthClient;
import com.cs.simlab.biz.auth.Session;
import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.ObjectProvider;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.LongAdder;

/**
 * 检查仿真排队引擎。
 *
 * <p>链路：HIS 缴费建单推 {@code ASSIGNED} 留存快照 → 设备科签到推 {@code ARRIVED} 开始排队 →
 * 本侧按随机 12~20 分钟候检采集 → 生成检查所见 / 结论 → 回调 HIS 落「已出结果 + 待审核报告」。
 * 排队计时、随机耗时、文案模板全在本工程；HIS 后端不内置任何仿真调度。
 *
 * <p>队列在内存：进程重启后由 {@link #reconcile()} 拉 HIS 已签到/检查中且无结果的单子补齐。
 */
@Component
public class InspectionSimService {

    private static final Logger log = LoggerFactory.getLogger(InspectionSimService.class);
    private static final DateTimeFormatter HHMM = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final String HEADER_TIMESTAMP = "X-Sim-Timestamp";
    private static final String HEADER_NONCE = "X-Sim-Nonce";
    private static final String HEADER_SIGNATURE = "X-Sim-Signature";

    /** 阴阳性：3-未见异常；2-阳性（轻度异常）。 */
    private static final int FLAG_NORMAL = 3;
    private static final int FLAG_ABNORMAL = 2;

    private final BizSimProperties props;
    private final ObjectProvider<InspectionMqBridge> mqBridge;
    private final SimTickScheduler ticker;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final SecureRandom random = new SecureRandom();

    private final ConcurrentHashMap<Long, Job> jobs = new ConcurrentHashMap<>();
    /** 检查号 → 记录号：影像设备回来的只有检查号（AccessionNumber），要能找回业务单。 */
    private final ConcurrentHashMap<String, Long> byRecordNo = new ConcurrentHashMap<>();
    private final LongAdder completed = new LongAdder();
    private final LongAdder failed = new LongAdder();
    /** 影像已完成但 HIS 队列里找不到对应检查单的检查号（孤儿单），只统计不落库。 */
    private final LongAdder orphanStudies = new LongAdder();
    /** 检查完成事件里元数据不可用或张数对不上的次数（StudyUID 缺失、序列求和与 imageCount 不符）。 */
    private final LongAdder badMetadata = new LongAdder();
    private final List<Map<String, Object>> recent = new java.util.concurrent.CopyOnWriteArrayList<>();

    private volatile boolean running;
    private HttpClient httpClient;
    private JsonHttp hisHttp;
    private AuthClient auth;
    private Session session;

    public InspectionSimService(BizSimProperties props, ObjectProvider<InspectionMqBridge> mqBridge,
                                SimTickScheduler ticker) {
        this.props = props;
        this.mqBridge = mqBridge;
        this.ticker = ticker;
    }

    @PostConstruct
    public void init() {
        BizSimProperties.InspectionSim cfg = props.getInspectionSim();
        if (!cfg.isEnabled()) {
            log.info("检查仿真未启用（cs-sim.inspection-sim.enabled=false）");
            return;
        }
        httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(3000))
                .build();
        running = true;
        ticker.registerAdaptive("inspection-sim", 0, Math.max(5, cfg.getPollIntervalSeconds()), this::pollTick);
        log.info("检查仿真排队引擎启动：耗时 {}-{} 分钟、异常比例 {}、回调路径 {}",
                cfg.getDurationMinMinutes(), cfg.getDurationMaxMinutes(),
                cfg.getAbnormalRatio(), cfg.getCallbackPath());
        log.info("检查仿真影像口径：设备上报完成后 {}-{} 分钟出报告，设备不上报时兜底 {} 分钟",
                cfg.getReportDelayMinMinutes(), cfg.getReportDelayMaxMinutes(),
                cfg.getImagingFallbackMinutes());
        if (cfg.isReconcileOnStart()) {
            // 启动对账是一次性任务：跑完返回 -1 收工
            ticker.registerAdaptive("inspection-sim-reconcile", 0, 60, () -> {
                try {
                    reconcile();
                } catch (Exception e) {
                    log.warn("检查仿真启动对账异常：{}", e.getMessage());
                }
                return -1;
            });
        }
    }

    @PreDestroy
    public void close() {
        running = false;
        ticker.cancel("inspection-sim");
        ticker.cancel("inspection-sim-reconcile");
    }

    // ── HIS 下发入口 ─────────────────────────────────────────

    /** 缴费建单：留存待检快照，尚未开始排队计时。 */
    public void assign(JsonNode payload) {
        upsert(payload, false);
    }

    /** 签到到检：开始排队计时，到期出结果。 */
    public void arrive(JsonNode payload) {
        upsert(payload, true);
    }

    private void upsert(JsonNode payload, boolean arrived) {
        long recordId = payload.path("recordId").asLong(0);
        if (recordId <= 0) {
            log.warn("检查仿真下发缺少 recordId，已忽略：{}", payload);
            return;
        }
        Job job = jobs.compute(recordId, (id, existing) -> {
            Job j = existing == null ? new Job(id) : existing;
            j.recordNo = payload.path("recordNo").asText("");
            j.patientName = payload.path("patientName").asText("");
            j.itemName = payload.path("inspectionItemName").asText("");
            j.itemCode = payload.path("inspectionItemCode").asText("");
            j.bodyPart = payload.path("bodyPart").asText("");
            j.deptName = payload.path("inspectionDeptName").asText("");
            j.clinicalDiagnosis = payload.path("clinicalDiagnosis").asText("");
            if (arrived) {
                // 重复投递的 ARRIVED（HIS 崩溃补发）不能重置排队计时，否则这单永远排不完
                boolean alreadyQueued = Job.QUEUED.equals(j.state) && j.dueAt != null;
                if (!alreadyQueued) {
                    j.arriveAt = Instant.now();
                    // 影像单要等设备真正扫完（STUDY_COMPLETE 会把 dueAt 提前到报告书写时延），
                    // 所以兜底拉长；心电、内镜这类没有影像设备的，仍按 12~20 分钟
                    boolean imaging = ImagingModality.isImaging(payload);
                    int minutes = imaging
                            ? Math.max(randomDurationMinutes(), props.getInspectionSim().getImagingFallbackMinutes())
                            : randomDurationMinutes();
                    j.imaging = imaging;
                    j.dueAt = j.arriveAt.plus(Duration.ofMinutes(minutes));
                    j.state = Job.QUEUED;
                    j.lastError = "";
                    // 观察台的「最近单」列表靠 addRecent 维护，签到时不记就看不到在排队的单
                    addRecent(j, "已签到");
                }
            } else if (j.arriveAt == null) {
                j.state = Job.ASSIGNED;
            }
            return j;
        });
        if (!job.recordNo.isBlank()) {
            byRecordNo.put(job.recordNo, recordId);
        }
        log.info("检查仿真接收 {}：{} {}（{}），到期 {}", arrived ? "签到" : "建单",
                job.recordNo, job.itemName, job.patientName,
                job.dueAt == null ? "未排队" : HHMM.format(LocalTime.now()
                        .plusSeconds(Duration.between(Instant.now(), job.dueAt).getSeconds())));
    }

    /**
     * 影像设备检查完成事件（STUDY_COMPLETE）。
     *
     * <p>把"到点就出报告"改成真实顺序：图先到、报告后写。收到这一单的检查完成，
     * 按检查号找回业务单，记下设备、StudyUID、图像数，再把出结果时刻改成
     * "现在 + 报告书写时延"（默认 3~8 分钟），不必再等 12~20 分钟的兜底。
     *
     * <p>重复投递（QoS1）按 StudyUID 去重；技师重扫产生新 StudyUID 时重新排报告时间。
     */
    public void onStudyComplete(JsonNode data) {
        String accession = data.path("accessionNumber").asText("").trim();
        if (accession.isEmpty()) {
            return;
        }
        // 先校验报文本身：StudyUID 缺失或序列不可信时，连"孤儿"都不该算，直接记元数据异常
        ImagingStudyMetadata.Check meta = ImagingStudyMetadata.check(data);
        if (!meta.acceptable()) {
            badMetadata.increment();
            log.warn("影像检查完成但元数据不可用（{}）：{} 设备 {}，本次不回填",
                    meta.reason(), accession, data.path("deviceId").asText(""));
            return;
        }
        Long recordId = byRecordNo.get(accession);
        Job job = recordId == null ? null : jobs.get(recordId);
        if (job == null) {
            orphanStudies.increment();
            log.warn("影像检查完成，但队列里没有这张单（孤儿检查号）：{} 设备 {}",
                    accession, data.path("deviceId").asText(""));
            return;
        }
        if (!meta.countConsistent()) {
            badMetadata.increment();
            log.warn("影像元数据张数不一致（{}）：{} 按序列求和 {} 张回填",
                    meta.reason(), accession, meta.imageCount());
        }
        String studyUid = meta.studyUid();
        synchronized (job) {
            boolean rescan = job.imagingArrived && !studyUid.equals(job.studyUid);
            if (Job.DONE.equals(job.state) || (job.imagingArrived && !rescan)) {
                return;
            }
            job.deviceId = data.path("deviceId").asText("");
            job.deviceStartedAt = data.path("startedAt").asText("");
            job.deviceEndedAt = data.path("endedAt").asText("");
            job.studyUid = studyUid;
            job.imageCount = meta.imageCount();
            job.imagingArrived = true;
            int min = Math.max(0, props.getInspectionSim().getReportDelayMinMinutes());
            int max = Math.max(min, props.getInspectionSim().getReportDelayMaxMinutes());
            int minutes = max == min ? min : ThreadLocalRandom.current().nextInt(min, max + 1);
            Instant reportAt = Instant.now().plus(Duration.ofMinutes(minutes));
            // 只提前不推后：设备扫得慢、原兜底更早时保留更早的时点
            if (rescan || job.dueAt == null || reportAt.isBefore(job.dueAt)) {
                job.dueAt = reportAt;
            }
            job.state = Job.QUEUED;
            addRecent(job, "影像到达");
            log.info("影像检查完成回填：{} {}（{} 张图像，{}），{} 分钟后出报告",
                    job.recordNo, job.itemName, job.imageCount, job.studyUid, minutes);
        }
    }

    /**
     * 按检查号取设备侧时点，供链路页把「上机 / 扫描 / 重建」三段补齐。
     * 队列里没有这张单（没派给设备、或不是本次仿真接的单）返回空表，由调用方标缺失。
     */
    public Map<String, String> studyTimeline(String recordNo) {
        if (recordNo == null || recordNo.isBlank()) {
            return Map.of();
        }
        Long recordId = byRecordNo.get(recordNo);
        Job job = recordId == null ? null : jobs.get(recordId);
        if (job == null) {
            return Map.of();
        }
        synchronized (job) {
            Map<String, String> m = new LinkedHashMap<>();
            m.put("start", job.deviceStartedAt);
            m.put("scan", job.deviceReconAt);
            m.put("recon", job.deviceEndedAt);
            m.put("deviceId", job.deviceId);
            m.put("studyUid", job.studyUid);
            return m;
        }
    }

    // ── 排队调度 ─────────────────────────────────────────────

    /**
     * 扫描完成（进入重建）：只记链路时点，不动报告排期。
     * 报告什么时候开始计时由 {@code STUDY_COMPLETE} 决定，两者不能混。
     */
    public void onStudyRecon(JsonNode data) {
        String accession = data.path("accessionNumber").asText("").trim();
        if (accession.isEmpty()) {
            return;
        }
        Long recordId = byRecordNo.get(accession);
        Job job = recordId == null ? null : jobs.get(recordId);
        if (job == null) {
            return;
        }
        synchronized (job) {
            if (job.deviceReconAt.isBlank()) {
                job.deviceReconAt = data.path("reconAt").asText("");
            }
        }
    }

    /** 排队节拍：每轮扫一次到期检查单，返回下一轮间隔秒数（&lt;=0 收口）。 */
    private long pollTick() {
        if (!running) {
            return -1;
        }
        try {
            scanDue();
        } catch (Exception e) {
            log.warn("检查仿真本轮扫描异常：{}", e.getMessage());
        }
        return Math.max(5, props.getInspectionSim().getPollIntervalSeconds());
    }

    private void scanDue() {
        Instant now = Instant.now();
        for (Job job : jobs.values()) {
            if (!Job.QUEUED.equals(job.state) || job.dueAt == null || now.isBefore(job.dueAt)) {
                continue;
            }
            emitResult(job);
        }
    }

    /** 到期生成所见结论并回调 HIS；失败按配置重试次数留 FAILED。 */
    private void emitResult(Job job) {
        BizSimProperties.InspectionSim cfg = props.getInspectionSim();
        Finding finding = Finding.of(job.itemName, job.bodyPart, cfg.getAbnormalRatio());

        ObjectNode body = objectMapper.createObjectNode();
        body.put("recordId", job.recordId);
        body.put("resultDescription", finding.description());
        body.put("resultConclusion", finding.conclusion());
        body.put("suggestions", finding.suggestion() == null ? "" : finding.suggestion());
        body.put("positiveFlag", finding.positiveFlag());
        body.put("source", "simlab");
        // 影像单把 StudyUID / 设备 / 图像数带回 HIS，报告与图像才对得上
        if (!job.studyUid.isBlank()) {
            body.put("studyUid", job.studyUid);
            body.put("deviceId", job.deviceId);
            body.put("imageCount", job.imageCount);
        }

        String bodyText = body.toString();

        // MQ 通道：结果直接发到 his/sim/exam/result，HIS 订阅回填；不再回调 HIS REST
        if ("mq".equalsIgnoreCase(cfg.getTransport())) {
            boolean published = mqBridge.getObject().publishResult(body);
            if (published) {
                onSuccess(job, finding);
            } else {
                onFailure(job, "MQ 未连接，结果未发布", "回调失败");
            }
            return;
        }

        byte[] bytes = bodyText.getBytes(StandardCharsets.UTF_8);
        String timestamp = String.valueOf(System.currentTimeMillis());
        String nonce = HexFormat.of().formatHex(random.generateSeed(16));
        String signature = sign(cfg.getSecret(), timestamp, nonce, bytes);

        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(props.getBaseUrl() + cfg.getCallbackPath()))
                    .timeout(Duration.ofMillis(10000))
                    .header("Content-Type", "application/json")
                    .header(HEADER_TIMESTAMP, timestamp)
                    .header(HEADER_NONCE, nonce)
                    .header(HEADER_SIGNATURE, signature)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(bytes))
                    .build();
            HttpResponse<String> resp = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            boolean ok = resp.statusCode() / 100 == 2 && resp.body() != null && resp.body().contains("\"code\":200");
            if (ok) {
                onSuccess(job, finding);
            } else {
                onFailure(job, "HTTP " + resp.statusCode() + " " + abbreviate(resp.body()), "回调失败");
            }
        } catch (Exception e) {
            onFailure(job, e.getClass().getSimpleName() + ": " + e.getMessage(), "回调异常");
        }
    }

    /** 结果已成功交给 HIS（HTTP 2xx 或 MQ 已发布）。 */
    private void onSuccess(Job job, Finding finding) {
        job.state = Job.DONE;
        job.finishedAt = Instant.now();
        job.finding = finding;
        completed.increment();
        addRecent(job, "已回传");
        log.info("检查结果已回传 HIS：{} {}（{}）", job.recordNo, job.itemName, job.patientName);
    }

    /** 回传失败：按重试次数退避，超过上限置 FAILED。 */
    private void onFailure(Job job, String error, String recentLabel) {
        BizSimProperties.InspectionSim cfg = props.getInspectionSim();
        job.retries++;
        job.lastError = error;
        if (job.retries >= cfg.getMaxRetries()) {
            job.state = Job.FAILED;
            failed.increment();
            addRecent(job, recentLabel);
            log.warn("检查结果回传失败（已达重试上限）：{} {}", job.recordNo, job.lastError);
        } else {
            job.dueAt = Instant.now().plus(Duration.ofMinutes(2L * job.retries));
            log.warn("检查结果回传失败，第 {} 次重试：{} {}", job.retries, job.recordNo, job.lastError);
        }
    }

    /** 崩溃恢复：拉 HIS 已签到(2)/检查中(3) 且无结果的单子补齐队列。MQ 模式下不走这里。 */
    private void reconcile() {
        BizSimProperties.InspectionSim cfg = props.getInspectionSim();
        if ("mq".equalsIgnoreCase(cfg.getTransport())) {
            log.info("检查仿真 MQ 模式：不拉 HIS 列表对账，在检单子由 HIS 端定时重发 ARRIVED 补齐");
            return;
        }
        try {
            ensureLogin();
            ObjectNode body = objectMapper.createObjectNode();
            body.put("pageNum", 1);
            body.put("pageSize", 200);
            CallResult r = hisHttp.post("/medicaltech/inspection/listPage", session.token(), body.toString());
            if (!r.transportOk() || r.bizCode() != 200) {
                log.warn("检查仿真启动对账拉取 HIS 列表失败：{} {}", r.bizCode(), r.message());
                return;
            }
            int seeded = 0;
            for (JsonNode n : r.data().path("records")) {
                int st = n.path("recordStatus").asInt(0);
                if (st != 2 && st != 3) {
                    continue;
                }
                String desc = n.path("resultDescription").asText("");
                if (!desc.isBlank()) {
                    continue;
                }
                long recordId = n.path("id").asLong(0);
                if (recordId <= 0 || jobs.containsKey(recordId)) {
                    continue;
                }
                ObjectNode payload = objectMapper.createObjectNode();
                payload.put("recordId", recordId);
                payload.put("recordNo", n.path("recordNo").asText(""));
                payload.put("patientName", n.path("patientName").asText(""));
                payload.put("inspectionItemName", n.path("inspectionItemName").asText(""));
                payload.put("inspectionItemCode", n.path("inspectionItemCode").asText(""));
                payload.put("bodyPart", n.path("bodyPart").asText(""));
                payload.put("inspectionDeptName", n.path("inspectionDeptName").asText(""));
                payload.put("clinicalDiagnosis", n.path("clinicalDiagnosis").asText(""));
                arrive(payload);
                seeded++;
            }
            if (seeded > 0) {
                log.info("检查仿真启动对账：补齐 {} 条在检待出结果单子", seeded);
            }
        } catch (Exception e) {
            log.warn("检查仿真启动对账异常：{}", e.getMessage());
        }
    }

    private synchronized void ensureLogin() {
        if (session != null && !session.token().isBlank()) {
            return;
        }
        hisHttp = new JsonHttp(props.getBaseUrl());
        auth = new AuthClient(hisHttp);
        session = auth.login(props.getUsername(), props.getPassword());
    }

    private int randomDurationMinutes() {
        BizSimProperties.InspectionSim cfg = props.getInspectionSim();
        int min = Math.max(1, cfg.getDurationMinMinutes());
        int max = Math.max(min, cfg.getDurationMaxMinutes());
        return ThreadLocalRandom.current().nextInt(min, max + 1);
    }

    // ── 看板 ────────────────────────────────────────────────

    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("running", running);
        BizSimProperties.InspectionSim cfg = props.getInspectionSim();
        Map<String, Object> conf = new LinkedHashMap<>();
        conf.put("durationMinutes", cfg.getDurationMinMinutes() + "-" + cfg.getDurationMaxMinutes());
        conf.put("abnormalRatio", cfg.getAbnormalRatio());
        m.put("config", conf);
        int queued = 0, done = 0, failedCount = 0;
        for (Job j : jobs.values()) {
            if (Job.DONE.equals(j.state)) {
                done++;
            } else if (Job.FAILED.equals(j.state)) {
                failedCount++;
            } else {
                queued++;
            }
        }
        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("queued", queued);
        metrics.put("done", done);
        metrics.put("failed", failedCount);
        metrics.put("completedTotal", completed.sum());
        metrics.put("failedTotal", failed.sum());
        metrics.put("orphanStudies", orphanStudies.sum());
        metrics.put("badMetadata", badMetadata.sum());
        m.put("metrics", metrics);
        m.put("jobs", List.copyOf(recent));
        return m;
    }

    private void addRecent(Job job, String stateLabel) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("at", HHMM.format(LocalTime.now()));
        row.put("recordNo", job.recordNo);
        row.put("patientName", job.patientName);
        row.put("itemName", job.itemName);
        row.put("bodyPart", job.bodyPart);
        row.put("state", stateLabel);
        row.put("error", job.lastError);
        recent.add(0, row);
        while (recent.size() > 40) {
            recent.remove(recent.size() - 1);
        }
    }

    // ── 签名 ────────────────────────────────────────────────

    /** 校验 HIS 下发请求的签名头；密钥未配置时一律拒绝。 */
    public boolean verify(String timestamp, String nonce, String signature, byte[] body) {
        String secret = props.getInspectionSim().getSecret();
        if (secret == null || secret.isBlank()
                || timestamp == null || nonce == null || signature == null) {
            return false;
        }
        String expected = sign(secret, timestamp.trim(), nonce.trim(), body);
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                signature.trim().getBytes(StandardCharsets.UTF_8));
    }

    static String sign(String secret, String timestamp, String nonce, byte[] body) {
        String canonical = timestamp + "\n" + nonce + "\n" + sha256Hex(body);
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("仿真互联签名计算失败", e);
        }
    }

    private static String sha256Hex(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 计算失败", e);
        }
    }

    private static String abbreviate(String text) {
        if (text == null) {
            return "";
        }
        return text.length() <= 200 ? text : text.substring(0, 200) + "...";
    }

    // ── 队列条目 ─────────────────────────────────────────────

    private static final class Job {
        static final String ASSIGNED = "ASSIGNED";
        static final String QUEUED = "QUEUED";
        static final String DONE = "DONE";
        static final String FAILED = "FAILED";

        final long recordId;
        String recordNo = "";
        String patientName = "";
        String itemName = "";
        String itemCode = "";
        String bodyPart = "";
        String deptName = "";
        String clinicalDiagnosis = "";
        Instant arriveAt;
        Instant dueAt;
        Instant finishedAt;
        String state = ASSIGNED;
        int retries;
        String lastError = "";
        Finding finding;

        // ── 影像 ──
        /** 是否影像类检查（CT / MR / DR / 超声）。 */
        boolean imaging;
        /** 影像是否已到达（收到 STUDY_COMPLETE，报告开始计时）。 */
        boolean imagingArrived;
        String deviceId = "";
        String deviceStartedAt = "";
        String deviceEndedAt = "";
        /** 扫描完成、进入重建的时刻（链路页"扫描"时点），报告计时仍从 deviceEndedAt 起。 */
        String deviceReconAt = "";
        String studyUid = "";
        int imageCount;

        Job(long recordId) {
            this.recordId = recordId;
        }
    }

    // ── 结果模板（按部位归类，正常 / 轻度异常两套文案） ──────────

    record Finding(String description, String conclusion, String suggestion, int positiveFlag) {

        static Finding of(String itemName, String bodyPart, double abnormalRatio) {
            String text = (itemName == null ? "" : itemName) + " " + (bodyPart == null ? "" : bodyPart);
            boolean abnormal = ThreadLocalRandom.current().nextDouble() < abnormalRatio;
            Category category = match(text);
            return abnormal ? category.abnormal() : category.normal();
        }

        private static Category match(String text) {
            if (containsAny(text, "心", "心电")) {
                return Category.HEART;
            }
            if (containsAny(text, "头颅", "脑")) {
                return Category.HEAD;
            }
            if (containsAny(text, "胸", "肺")) {
                return Category.CHEST;
            }
            if (containsAny(text, "腹", "胃", "肠", "肝", "胆", "胰", "脾", "肾", "上消化")) {
                return Category.ABDOMEN;
            }
            if (containsAny(text, "骨", "关节", "四肢", "颈", "腰", "脊柱")) {
                return Category.LIMB;
            }
            return Category.GENERIC;
        }

        private static boolean containsAny(String text, String... keys) {
            for (String key : keys) {
                if (text.contains(key)) {
                    return true;
                }
            }
            return false;
        }
    }

    private enum Category {

        CHEST(
                List.of(
                        "胸廓对称，气管居中。双肺野清晰，肺纹理走行自然，未见明显斑片、结节及肿块影；双侧肺门不大，心影大小形态在正常范围，双侧膈面光滑，肋膈角锐利。",
                        "双肺纹理稍增多，未见实质性浸润灶；心影形态正常，双膈面光整，肋膈角锐利。"),
                "胸部未见明显异常。",
                List.of(
                        "右下肺野可见斑片状密度增高影，边缘模糊；余肺野清晰，双侧肋膈角尚锐利，心影形态正常。",
                        "双肺纹理增多紊乱，左肺野可见小片状模糊影；心膈未见明显异常。"),
                "肺部感染性病变可能，建议结合临床症状，必要时复查胸片或进一步胸部 CT 检查。",
                "建议呼吸科随诊，必要时进一步胸部 CT 检查。"),
        HEAD(
                List.of(
                        "脑实质内未见明显异常密度/信号影，灰白质分界清晰；脑室系统大小形态正常，脑沟、脑裂无增宽，中线结构居中。",
                        "颅骨骨质结构完整，颅内未见明显占位及出血灶，中线结构居中。"),
                "头颅未见明显异常。",
                List.of(
                        "右侧额叶可见一小片状低密度影，边界欠清；脑室系统未见明显扩张，中线结构居中。",
                        "基底节区可见点状缺血灶，余脑实质未见明显异常信号，中线居中。"),
                "缺血灶可能，建议结合临床，必要时行头颅 MRI 进一步检查。",
                "建议神经内科随诊，控制血压、血脂，必要时复查头颅 CT/MRI。"),
        HEART(
                List.of(
                        "窦性心律，心律齐，各导联波形形态及电压未见明显异常。",
                        "心律规整，心率在正常范围，未见明显异常波形及 ST-T 段改变。"),
                "心电图未见明显异常。",
                List.of(
                        "部分导联 ST-T 段轻度改变，心律齐。",
                        "窦性心律，偶发室上性早搏，部分导联 T 波低平。"),
                "提示心肌复极异常可能，建议结合临床症状及既往心电图对比。",
                "建议心内科就诊，必要时行动态心电图及心脏超声检查。"),
        ABDOMEN(
                List.of(
                        "肝胆胰脾肾形态大小未见明显异常，实质回声均匀，未见占位性病变；腹腔未见明显积液及游离气体。",
                        "胃腔充盈可，管壁层次清晰，未见明显增厚及占位；余腹部脏器未见明显异常。"),
                "腹部脏器未见明显异常。",
                List.of(
                        "胆囊壁稍毛糙，腔内未见明显强回声团；余肝胆胰脾未见明显异常。",
                        "肝脏回声稍增粗，未见明确占位；门静脉内径正常。"),
                "胆囊炎征象/肝实质回声改变，请结合临床症状。",
                "建议消化科随诊，清淡饮食，必要时复查腹部超声。"),
        LIMB(
                List.of(
                        "关节对位良好，骨质结构完整，骨皮质连续，关节间隙未见明显狭窄；周围软组织未见明显肿胀。",
                        "骨质密度均匀，未见骨折线及骨质破坏，关节关系正常。"),
                "骨关节未见明显异常。",
                List.of(
                        "骨质连续性未见中断，关节对位可；局部软组织稍肿胀。",
                        "关节间隙轻度变窄，边缘可见少许骨质增生改变。"),
                "软组织损伤/退行性改变可能，建议结合外伤史及症状。",
                "建议骨科随诊，对症处理，必要时复查影像。"),
        GENERIC(
                List.of("本次检查所见未见明显异常改变。"),
                "未见明显异常。",
                List.of("本次检查可见一处轻度异常改变，详见检查描述；建议结合临床综合判断。"),
                "请结合临床症状及既往检查结果综合判断，必要时复查。",
                "建议相关科室随诊，必要时进一步检查。");

        private final List<String> normalDescriptions;
        private final String normalConclusion;
        private final List<String> abnormalDescriptions;
        private final String abnormalConclusion;
        private final String abnormalSuggestion;

        Category(List<String> normalDescriptions, String normalConclusion,
                 List<String> abnormalDescriptions, String abnormalConclusion, String abnormalSuggestion) {
            this.normalDescriptions = normalDescriptions;
            this.normalConclusion = normalConclusion;
            this.abnormalDescriptions = abnormalDescriptions;
            this.abnormalConclusion = abnormalConclusion;
            this.abnormalSuggestion = abnormalSuggestion;
        }

        Finding normal() {
            return new Finding(pick(normalDescriptions), normalConclusion, null, FLAG_NORMAL);
        }

        Finding abnormal() {
            return new Finding(pick(abnormalDescriptions), abnormalConclusion, abnormalSuggestion, FLAG_ABNORMAL);
        }

        private static String pick(List<String> options) {
            return options.get(ThreadLocalRandom.current().nextInt(options.size()));
        }
    }
}
