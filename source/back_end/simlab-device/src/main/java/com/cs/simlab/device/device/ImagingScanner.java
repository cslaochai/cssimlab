package com.cs.simlab.device.device;

import com.cs.simlab.device.config.DevicePlatformProperties;
import com.fasterxml.jackson.databind.JsonNode;
import org.eclipse.paho.client.mqttv3.MqttException;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;

/**
 * 医学影像扫描设备（CT / MRI / DR / 超声）。
 *
 * <p>共性流程：待机 → 预热 → 扫描中（进度 0→100）→ 图像重建/后处理 → 待机；
 * 各类设备的专属指标（管电压/管电流/层数、序列/通道、摄片数、探头/帧率）按类型装配。
 * 影像设备是市电驱动的大型固定装备，没有电池概念。
 *
 * <p>工作列表：RIS 按 DICOM MWL 的口径把"这一单是谁"下发到 {@code .../cmd}，设备接单后
 * 以检查号（accessionNumber）上机，不再本地自增检查号。队列空时仍可自由扫描（绿色通道
 * 先扫后补登记），这类单标记 manual，不产生 HIS 结果。
 */
public class ImagingScanner extends DeviceRuntime {

    /** 工作列表上限：真实设备排到十几单就会提示"预约已满"。 */
    private static final int MAX_WORKLIST = 20;

    private static final DateTimeFormatter UID_TS = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");

    /** 工作列表（FIFO），等价于 DICOM MWL 的 Scheduled Procedure Step 队列。 */
    private final Deque<Order> worklist = new ArrayDeque<>();
    /** 当前上机单；为空表示自由扫描。 */
    private volatile Order current;

    private final String room;

    /** 阶段：IDLE 待机 / WARMING 预热 / SCANNING 扫描中 / PROCESSING 后处理 / ALARM 告警。 */
    private String phase = "IDLE";
    private int ticksInPhase;
    private int warmupTicks;
    private int scanTicks;
    private int processTicks;
    private double progress;
    private int studiesDone;
    private int imagesDone;
    private String examRef = "";
    /** 本次检查是否由工作列表派单（false = 无单自由扫描，不产生 HIS 结果）。 */
    private boolean manualStudy = true;
    private String studyStartedAt = "";

    // CT / DR 通用射线参数
    private double kvp;
    private double ma;
    private double mas;
    private int sliceCount;
    // MRI
    private String sequence = "T1WI";
    private int channels = 16;
    private double gradientTemp;
    // DR
    private int views;
    private int exposureMs;
    // 超声
    private String probe = "凸阵探头";
    private double depthMm;
    private double frameRate;

    private static final String[] MRI_SEQUENCES = {"T1WI", "T2WI", "DWI", "FLAIR", "T1WI增强"};
    private static final String[] US_PROBES = {"凸阵探头", "线阵探头", "腔内探头"};

    /** 一条工作列表预约：字段口径与 HIS 检查记录一致，不另造一套。 */
    private record Order(String accessionNumber, long recordId, String patientName,
                         int sex, int age, String itemCode, String itemName,
                         String bodyPart, String scheduledAt) {
    }

    public ImagingScanner(DevicePlatformProperties props, ScheduledExecutorService scheduler,
                          String type, String id, String room, long intervalMs) throws MqttException {
        super(props, scheduler, type, id, intervalMs);
        this.room = room;
        declarePower("mains", "插电");
        this.warmupTicks = 2 + rnd.nextInt(3);
        this.scanTicks = 6 + rnd.nextInt(7);
        this.processTicks = 2 + rnd.nextInt(2);
        this.gradientTemp = 18 + gaussian() * 0.5;
        this.depthMm = 120 + gaussian() * 10;
        this.frameRate = 30 + gaussian() * 3;
        // 开局先预热，避免一上来全是待机
        enterPhase("WARMING");
    }

    /**
     * 状态/遥测只报设备自身：机房、累计例数、本机排队深度。
     * 检查号、患者姓名、患者检查状态一律不进设备通道——那些走业务 MQ（MWL 下发、MPPS 回传、
     * his/sim/exam/result 回写），由 HIS 消费后自己展示。
     */
    @Override
    protected Map<String, Object> statusExtra() {
        Map<String, Object> m = new LinkedHashMap<>(super.statusExtra());
        m.put("room", room);
        m.put("studiesDone", studiesDone);
        m.put("worklistSize", peekWorklistSize());
        return m;
    }

    /** 当前上机检查号：仅供本机逻辑与单元测试使用，不对外发布。 */
    String currentAccession() {
        return current == null ? "" : current.accessionNumber();
    }

    /** 本机检查引用：仅供本机逻辑与单元测试使用，不对外发布。 */
    String localExamRef() {
        return examRef;
    }

    private void enterPhase(String next) {
        phase = next;
        ticksInPhase = 0;
        if ("WARMING".equals(next)) {
            progress = 0;
        } else if ("SCANNING".equals(next)) {
            startStudy();
        }
        updateState(phase);
    }

    // ── 工作列表（MWL 等价）─────────────────────────────────────

    /**
     * 指令分流：接单 / 撤单属于工作列表，必须接受；扫描参数只在操作台设，一律拒绝。
     * 这与真实设备的边界一致 —— MWL 下发患者与检查信息，参数永远在本地。
     */
    @Override
    protected void onCommand(JsonNode payload) {
        String requestId = payload.path("requestId").asText(null);
        String cmd = payload.path("type").asText("");
        JsonNode data = payload.has("data") && payload.get("data").isObject()
                ? payload.get("data") : payload;
        switch (cmd) {
            case "MWL_ASSIGN" -> acceptOrder(requestId, data);
            case "MWL_CANCEL" -> cancelOrder(requestId, data);
            default -> publishAck(requestId, false, "影像设备检查参数须由本机操作台设置");
        }
    }

    private void acceptOrder(String requestId, JsonNode data) {
        String accession = data.path("accessionNumber").asText("").trim();
        if (accession.isEmpty()) {
            publishAck(requestId, false, "accessionNumber 为空，拒绝接单");
            return;
        }
        synchronized (worklist) {
            // 正在扫的那一单不能被新下发顶掉；重复下发按幂等回执，不追加队列
            if (current != null && accession.equals(current.accessionNumber())) {
                publishAck(requestId, true, "该检查已在上机，忽略重复下发");
                return;
            }
            for (Order o : worklist) {
                if (accession.equals(o.accessionNumber())) {
                    publishAck(requestId, true, "已在工作列表，忽略重复下发");
                    return;
                }
            }
            if (worklist.size() >= MAX_WORKLIST) {
                publishAck(requestId, false, "工作列表已满（" + MAX_WORKLIST + "），请稍后再派");
                return;
            }
            worklist.addLast(new Order(
                    accession,
                    data.path("recordId").asLong(0),
                    data.path("patientName").asText(""),
                    data.path("sex").asInt(9),
                    data.path("age").asInt(0),
                    data.path("itemCode").asText(""),
                    data.path("itemName").asText(""),
                    data.path("bodyPart").asText(""),
                    data.path("scheduledAt").asText("")));
            publishStatus(state);
            publishAck(requestId, true, "已加入工作列表，当前排队 " + worklist.size() + " 单");
        }
    }

    private void cancelOrder(String requestId, JsonNode data) {
        String accession = data.path("accessionNumber").asText("").trim();
        if (accession.isEmpty()) {
            publishAck(requestId, false, "accessionNumber 为空");
            return;
        }
        synchronized (worklist) {
            if (current != null && accession.equals(current.accessionNumber())) {
                publishAck(requestId, false, "该检查正在扫描，不能取消");
                return;
            }
            boolean removed = worklist.removeIf(o -> accession.equals(o.accessionNumber()));
            publishStatus(state);
            publishAck(requestId, removed, removed ? "已从工作列表移除" : "工作列表中无此单");
        }
    }

    private Order pollOrder() {
        synchronized (worklist) {
            return worklist.pollFirst();
        }
    }

    private int peekWorklistSize() {
        synchronized (worklist) {
            return worklist.size();
        }
    }

    // ── 扫描物理过程 ────────────────────────────────────────────

    private void startStudy() {
        Order order = pollOrder();
        if (order != null) {
            current = order;
            examRef = order.accessionNumber();
            manualStudy = false;
        } else {
            current = null;
            examRef = "EX-" + seq.incrementAndGet();
            manualStudy = true;
        }
        studyStartedAt = now();
        progress = 0;
        sliceCount = 0;
        views = 0;
        switch (type) {
            case "ct" -> {
                kvp = 120 + gaussian() * 5;
                ma = 180 + gaussian() * 30;
                sliceCount = 20 + rnd.nextInt(60);
            }
            case "mri" -> {
                sequence = MRI_SEQUENCES[rnd.nextInt(MRI_SEQUENCES.length)];
                channels = rnd.nextBoolean() ? 16 : 32;
                sliceCount = 15 + rnd.nextInt(40);
            }
            case "dr" -> {
                kvp = 70 + gaussian() * 8;
                mas = 20 + gaussian() * 6;
                views = 1 + rnd.nextInt(2);
                exposureMs = rnd.nextInt(8, 25);
            }
            case "ultrasound" -> {
                probe = US_PROBES[rnd.nextInt(US_PROBES.length)];
                depthMm = 120 + gaussian() * 10;
                frameRate = 30 + gaussian() * 3;
            }
            default -> {
            }
        }
        publishEvent("STUDY_START", examRef + " 开始扫描", 1, studyData(false));
    }

    @Override
    protected void step() {
        ticksInPhase++;
        switch (phase) {
            case "WARMING" -> {
                if (ticksInPhase >= warmupTicks) {
                    enterPhase("SCANNING");
                }
            }
            case "SCANNING" -> {
                progress = Math.min(100, progress + 100.0 / scanTicks);
                driftTypeMetrics();
                if (progress >= 100) {
                    publishEvent("STUDY_RECON", examRef + " 扫描完成，进入图像重建", 1);
                    enterPhase("PROCESSING");
                }
            }
            case "PROCESSING" -> {
                if (ticksInPhase >= processTicks) {
                    studiesDone++;
                    imagesDone++;
                    // MPPS COMPLETED 的口径：重建完成、图像已发出，这一单才算检查结束
                    publishEvent("STUDY_COMPLETE", examRef + " 检查完成，图像已发送", 1, studyData(true));
                    current = null;
                    enterPhase("IDLE");
                }
            }
            default -> {
                // 待机：工作列表里有单就不用等，直接预热接下一位受检者
                boolean queued = peekWorklistSize() > 0;
                if (queued || chance(probPerTick(0.25, true, props.getFaultScale()))) {
                    enterPhase("WARMING");
                }
            }
        }

        // 偶发球管/梯度温偏高告警，下一阶段自动恢复，不长期挂死
        if ("ct".equals(type) && chance(probPerTick(0.05, true, props.getFaultScale()))) {
            publishEvent("TUBE_HOT", "球管温度偏高，暂停扫描散热", 2);
        }

        publishTelemetry(metricsForType(), null, null);
    }

    private void driftTypeMetrics() {
        if ("ct".equals(type)) {
            kvp += 0.1 * (120 - kvp) + gaussian() * 1.5;
            ma += 0.1 * (200 - ma) + gaussian() * 5;
            mas = kvp * ma / 1000.0;
        } else if ("mri".equals(type)) {
            gradientTemp += 0.1 * (18 - gradientTemp) + gaussian() * 0.2;
        } else if ("dr".equals(type)) {
            mas += 0.1 * (22 - mas) + gaussian() * 1;
        } else if ("ultrasound".equals(type)) {
            depthMm += 0.1 * (120 - depthMm) + gaussian() * 2;
            frameRate += 0.1 * (30 - frameRate) + gaussian() * 1;
        }
    }

    private Map<String, Object> metricsForType() {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("progressPct", (int) Math.round(progress));
        v.put("studiesDone", studiesDone);
        v.put("imagesDone", imagesDone);
        v.put("room", room);
        v.put("worklistSize", peekWorklistSize());
        switch (type) {
            case "ct" -> {
                v.put("kvp", (int) Math.round(kvp));
                v.put("ma", (int) Math.round(ma));
                v.put("doseMas", round1(mas));
                v.put("sliceCount", sliceCount);
            }
            case "mri" -> {
                v.put("sequence", sequence);
                v.put("channels", channels);
                v.put("sliceCount", sliceCount);
                v.put("gradientTempC", round1(gradientTemp));
            }
            case "dr" -> {
                v.put("kvp", (int) Math.round(kvp));
                v.put("mas", round1(mas));
                v.put("views", views);
                v.put("exposureMs", exposureMs);
            }
            case "ultrasound" -> {
                v.put("probe", probe);
                v.put("depthMm", (int) Math.round(depthMm));
                v.put("frameRate", (int) Math.round(frameRate));
            }
            default -> {
            }
        }
        return v;
    }

    /**
     * 检查事件体：带检查号、Study UID 与序列清单，等价于 MPPS + C-STORE 的元数据部分。
     * 像素不在这里传，真实环境由设备直发 PACS。
     */
    private Map<String, Object> studyData(boolean complete) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("accessionNumber", manualStudy ? "" : examRef);
        data.put("manual", manualStudy);
        data.put("deviceId", id);
        data.put("modality", type.toUpperCase());
        data.put("room", room);
        data.put("startedAt", studyStartedAt);
        if (complete) {
            data.put("endedAt", now());
            data.put("studyUid", studyUid());
            data.put("series", seriesList());
            data.put("imageCount", imageCount());
            if ("ct".equals(type)) {
                data.put("doseMas", round1(mas));
            }
        }
        if (current != null) {
            data.put("recordId", current.recordId());
            data.put("patientName", maskName(current.patientName()));
            data.put("bodyPart", current.bodyPart());
        }
        return data;
    }

    /** 序列清单：仿真只描述"有几个序列、每个多少帧"，不造像素。 */
    private List<Map<String, Object>> seriesList() {
        List<Map<String, Object>> series = new ArrayList<>();
        Map<String, Object> first = new LinkedHashMap<>();
        first.put("seriesNumber", 1);
        switch (type) {
            case "ct" -> {
                first.put("sopClass", "CT Image Storage");
                first.put("instanceCount", sliceCount);
            }
            case "mri" -> {
                first.put("sopClass", "MR Image Storage");
                first.put("instanceCount", sliceCount);
            }
            case "dr" -> {
                first.put("sopClass", "DX Image Storage");
                first.put("instanceCount", Math.max(1, views));
            }
            default -> {
                first.put("sopClass", "US Image Storage");
                first.put("instanceCount", 1);
            }
        }
        first.put("modality", type.toUpperCase());
        series.add(first);
        return series;
    }

    private int imageCount() {
        return switch (type) {
            case "ct", "mri" -> sliceCount;
            case "dr" -> Math.max(1, views);
            default -> 1;
        };
    }

    /** Study UID：接了真 PACS 就换成 PACS 的 Root；现在按检查记录号 + 时刻派生，全局唯一。 */
    private String studyUid() {
        long rec = current == null ? 0 : current.recordId();
        String stamp = LocalDateTime.now().format(UID_TS);
        long tail = rec > 0 ? rec : Math.abs((long) id.hashCode());
        return "1.2.826.0.1.3680043.10.1." + tail + "." + stamp;
    }

    private static String maskName(String name) {
        if (name == null || name.isBlank()) {
            return "";
        }
        return name.length() <= 1 ? name : name.charAt(0) + "*";
    }
}
