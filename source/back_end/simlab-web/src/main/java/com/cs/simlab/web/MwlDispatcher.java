package com.cs.simlab.web;

import com.cs.simlab.device.config.DevicePlatformProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken;
import org.eclipse.paho.client.mqttv3.MqttAsyncClient;
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 影像设备工作列表派发（DICOM MWL 的等价实现）。
 *
 * <p>真实 RIS 靠 DICOM C-FIND 让设备自己来拉工作列表；仿真里用 MQTT 反向推：
 * 订阅 {@code his/iot/+/+/status} 拿到在线设备清单，HIS 推来 ARRIVED 后，按项目类型
 * 选一台设备，把"这一单是谁"发到 {@code his/iot/{type}/{deviceId}/cmd}。
 *
 * <p>三条约束：
 * <ul>
 *   <li>同一检查号固定落同一台设备（按检查号散列），HIS 重投 ARRIVED 时不会换机器；</li>
 *   <li>10 分钟窗口内同一检查号只派一次，避免补发把工作列表刷成重复条目；</li>
 *   <li>只派影像类项目。心电、内镜、肺功能不走影像设备，匹配不到就不派。</li>
 * </ul>
 */
@Component
public class MwlDispatcher {

    private static final Logger log = LoggerFactory.getLogger(MwlDispatcher.class);

    /** HIS 的 ARRIVED 会补发，这个窗口内同一检查号不重复派单。 */
    private static final long DEDUP_WINDOW_MS = 10 * 60 * 1000L;
    /** 派单记录上限，超过就清过期项，避免常驻进程内存无限涨。 */
    private static final int DEDUP_MAX = 5000;

    private final DevicePlatformProperties deviceProps;
    private final ObjectMapper json = new ObjectMapper();

    /** 在线设备：key = type/deviceId，value = 最近一次 retained 状态。 */
    private final Map<String, Slot> slots = new ConcurrentHashMap<>();
    /** 已派出去的检查号 → 派单时刻。 */
    private final Map<String, Long> dispatched = new ConcurrentHashMap<>();

    private final AtomicBoolean closing = new AtomicBoolean(false);

    private volatile MqttAsyncClient client;

    /** 一台在线设备：类型决定能接哪类项目，id 是设备号。 */
    private record Slot(String type, String id, String state) {
    }

    public MwlDispatcher(DevicePlatformProperties deviceProps) {
        this.deviceProps = deviceProps;
    }

    @PostConstruct
    public void start() {
        Thread.ofPlatform().name("mwl-dispatcher").daemon(true).start(this::connectLoop);
    }

    @PreDestroy
    public void close() {
        closing.set(true);
        MqttAsyncClient c = client;
        if (c != null) {
            try {
                c.disconnectForcibly(1_000, 1_000, false);
                c.close();
            } catch (Exception ignored) {
            }
        }
    }

    // ── 设备在线清单 ────────────────────────────────────────────

    private void connectLoop() {
        int attempt = 0;
        while (!closing.get()) {
            try {
                if (client == null) {
                    client = new MqttAsyncClient(deviceProps.getBroker(),
                            deviceProps.getClientIdPrefix() + "-mwl-" + ProcessHandle.current().pid(),
                            new MemoryPersistence());
                    client.setCallback(new MqttCallbackExtended() {
                        @Override
                        public void connectComplete(boolean reconnect, String serverURI) {
                            subscribe();
                        }

                        @Override
                        public void connectionLost(Throwable cause) {
                            log.warn("[MWL] 连接断开：{}", cause == null ? "unknown" : cause.getMessage());
                            Thread.ofPlatform().name("mwl-reconnect").daemon(true).start(MwlDispatcher.this::connectLoop);
                        }

                        @Override
                        public void messageArrived(String topic, MqttMessage message) {
                            onStatus(topic, new String(message.getPayload(), StandardCharsets.UTF_8));
                        }

                        @Override
                        public void deliveryComplete(IMqttDeliveryToken token) {
                        }
                    });
                }
                MqttConnectOptions opts = new MqttConnectOptions();
                opts.setCleanSession(true);
                opts.setAutomaticReconnect(false);
                opts.setConnectionTimeout(10);
                opts.setKeepAliveInterval(30);
                client.connect(opts).waitForCompletion(10_000);
                subscribe();
                log.info("[MWL] 已连接 {}，开始跟踪在线影像设备", deviceProps.getBroker());
                return;
            } catch (Exception e) {
                attempt++;
                long delay = Math.min(30, attempt * 3L);
                log.warn("[MWL] 连接失败（第 {} 次）：{}", attempt, e.getMessage());
                sleep(delay);
            }
        }
    }

    private void subscribe() {
        MqttAsyncClient c = client;
        if (c == null) {
            return;
        }
        try {
            // retained 状态让派单器一上线就能看到全部在跑的设备，不用等下一次状态变化
            c.subscribe(deviceProps.getTopicPrefix() + "/+/+/status", 1).waitForCompletion(5_000);
        } catch (Exception e) {
            log.warn("[MWL] 订阅设备状态失败：{}", e.getMessage());
        }
    }

    /** 主题 {@code his/iot/{type}/{deviceId}/status}：状态本身就是在线/离线证据。 */
    private void onStatus(String topic, String payload) {
        String prefix = deviceProps.getTopicPrefix() + "/";
        if (topic == null || !topic.startsWith(prefix)) {
            return;
        }
        String[] parts = topic.substring(prefix.length()).split("/");
        if (parts.length < 3 || !"status".equals(parts[2])) {
            return;
        }
        try {
            String state = json.readTree(payload).path("state").asText("OFFLINE");
            slots.put(parts[0] + "/" + parts[1], new Slot(parts[0], parts[1], state));
        } catch (Exception e) {
            log.warn("[MWL] 状态报文解析失败 {}：{}", topic, e.getMessage());
        }
    }

    // ── 派单 ────────────────────────────────────────────────────

    /**
     * 收到到检（ARRIVED）后派单。调用方是 MQ 工作线程，这里不阻塞业务。
     *
     * @param data HIS 推来的检查单快照（含 recordId / recordNo / inspectionItemName 等）
     */
    public void dispatch(JsonNode data) {
        String accession = data.path("recordNo").asText("").trim();
        if (accession.isEmpty()) {
            log.warn("[MWL] 检查单缺少 recordNo，无法绑定检查号，跳过派单");
            return;
        }
        String modality = ImagingModality.infer(data);
        if (modality == null) {
            // 心电、内镜、肺功能这类不走影像设备，属于正常跳过，不打 WARN
            log.debug("[MWL] {} 不是影像类项目（{}），不派设备", accession,
                    data.path("inspectionItemName").asText(""));
            return;
        }
        long now = System.currentTimeMillis();
        Long last = dispatched.get(accession);
        if (last != null && now - last < DEDUP_WINDOW_MS) {
            return;
        }
        if (dispatched.size() > DEDUP_MAX) {
            dispatched.entrySet().removeIf(e -> now - e.getValue() > DEDUP_WINDOW_MS);
        }

        List<Slot> candidates = new ArrayList<>();
        for (Slot s : slots.values()) {
            if (!modality.equals(s.type()) || "OFFLINE".equals(s.state())) {
                continue;
            }
            candidates.add(s);
        }
        if (candidates.isEmpty()) {
            log.warn("[MWL] {}（{}）没有在线的 {} 设备可接，暂不派单", accession,
                    data.path("inspectionItemName").asText(""), modality);
            return;
        }
        candidates.sort(Comparator.comparing(Slot::id));
        // 同一检查号固定落同一台：按检查号散列，重投不会换机器
        Slot target = candidates.get(Math.floorMod(accession.hashCode(), candidates.size()));

        if (publishOrder(target, data, accession, modality)) {
            dispatched.put(accession, now);
            log.info("[MWL] {} 已派 {}/{}（{} {}）", accession, target.type(), target.id(),
                    data.path("bodyPart").asText(""), data.path("patientName").asText(""));
        }
    }

    private boolean publishOrder(Slot target, JsonNode data, String accession, String modality) {
        MqttAsyncClient c = client;
        if (c == null || !c.isConnected()) {
            log.warn("[MWL] {} 未派发：MQ 未连接", accession);
            return false;
        }
        try {
            ObjectNode env = json.createObjectNode();
            env.put("requestId", "mwl-" + accession);
            env.put("type", "MWL_ASSIGN");
            env.put("ts", System.currentTimeMillis());
            ObjectNode d = env.putObject("data");
            d.put("accessionNumber", accession);
            d.put("recordId", data.path("recordId").asLong(0));
            d.put("patientName", data.path("patientName").asText(""));
            // 性别、年龄沿用 HIS 主数据口径（1/2/9），影像侧不另立一套
            d.put("sex", data.path("gender").asInt(9));
            d.put("age", data.path("age").asInt(0));
            d.put("itemCode", data.path("inspectionItemCode").asText(""));
            d.put("itemName", data.path("inspectionItemName").asText(""));
            d.put("bodyPart", data.path("bodyPart").asText(""));
            d.put("modality", modality.toUpperCase());
            d.put("scheduledAt", data.path("checkInTime").asText(""));
            d.put("deptName", data.path("inspectionDeptName").asText(""));

            String topic = deviceProps.getTopicPrefix() + "/" + target.type() + "/" + target.id() + "/cmd";
            MqttMessage msg = new MqttMessage(json.writeValueAsBytes(env));
            msg.setQos(1);
            c.publish(topic, msg);
            return true;
        } catch (Exception e) {
            log.warn("[MWL] 派单发布异常 {}：{}", accession, e.getMessage());
            return false;
        }
    }

    // ── 看板 ────────────────────────────────────────────────────

    /** 派单器状态：连接、在线设备、已派单数，供观察台只读展示。 */
    public Map<String, Object> stats() {
        Map<String, Object> m = new LinkedHashMap<>();
        MqttAsyncClient c = client;
        m.put("connected", c != null && c.isConnected());
        List<String> devices = new ArrayList<>();
        for (Slot s : slots.values()) {
            if (!"OFFLINE".equals(s.state())) {
                devices.add(s.type() + "/" + s.id() + " · " + s.state());
            }
        }
        devices.sort(String::compareTo);
        m.put("onlineDevices", devices);
        m.put("dispatchedTotal", dispatched.size());
        return m;
    }

    private static void sleep(long seconds) {
        try {
            Thread.sleep(seconds * 1000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
