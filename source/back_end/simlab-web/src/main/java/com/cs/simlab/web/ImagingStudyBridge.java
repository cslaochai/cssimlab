package com.cs.simlab.web;

import com.cs.simlab.device.config.DevicePlatformProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken;
import org.eclipse.paho.client.mqttv3.MqttAsyncClient;
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;

/**
 * 影像检查完成事件接入：把设备的 {@code STUDY_COMPLETE} 转成检查仿真的输入。
 *
 * <p>这就是 MPPS COMPLETED 在这一层的等价物：设备扫完、图像已发，报告才开始计时。
 * 只处理影像设备（CT / MR / DR / 超声）的完成事件；手工扫描（没有检查号）一律跳过，
 * 那种单不归 HIS 管。
 *
 * <p>与 {@link MwlDispatcher} 分工：那边的方向是 RIS → 设备（派单），这边是设备 → RIS（检查完成）。
 */
@Component
public class ImagingStudyBridge {

    private static final Logger log = LoggerFactory.getLogger(ImagingStudyBridge.class);

    private final DevicePlatformProperties deviceProps;
    private final InspectionSimService simService;
    private final ObjectMapper json = new ObjectMapper();

    private final AtomicBoolean closing = new AtomicBoolean(false);
    private final LongAdder received = new LongAdder();

    private volatile MqttAsyncClient client;

    public ImagingStudyBridge(DevicePlatformProperties deviceProps, InspectionSimService simService) {
        this.deviceProps = deviceProps;
        this.simService = simService;
    }

    @PostConstruct
    public void start() {
        Thread.ofPlatform().name("imaging-study-bridge").daemon(true).start(this::connectLoop);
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

    private void connectLoop() {
        int attempt = 0;
        while (!closing.get()) {
            try {
                if (client == null) {
                    client = new MqttAsyncClient(deviceProps.getBroker(),
                            deviceProps.getClientIdPrefix() + "-study-" + ProcessHandle.current().pid(),
                            new MemoryPersistence());
                    client.setCallback(new MqttCallbackExtended() {
                        @Override
                        public void connectComplete(boolean reconnect, String serverURI) {
                            subscribe();
                        }

                        @Override
                        public void connectionLost(Throwable cause) {
                            log.warn("[STUDY] 连接断开：{}", cause == null ? "unknown" : cause.getMessage());
                            Thread.ofPlatform().name("study-reconnect").daemon(true).start(ImagingStudyBridge.this::connectLoop);
                        }

                        @Override
                        public void messageArrived(String topic, MqttMessage message) {
                            onEvent(topic, new String(message.getPayload(), StandardCharsets.UTF_8));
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
                log.info("[STUDY] 已连接 {}，开始接收影像设备检查完成事件", deviceProps.getBroker());
                return;
            } catch (Exception e) {
                attempt++;
                log.warn("[STUDY] 连接失败（第 {} 次）：{}", attempt, e.getMessage());
                try {
                    Thread.sleep(Math.min(30, attempt * 3L) * 1000L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private void subscribe() {
        MqttAsyncClient c = client;
        if (c == null) {
            return;
        }
        try {
            c.subscribe(deviceProps.getTopicPrefix() + "/+/+/event", 1).waitForCompletion(5_000);
        } catch (Exception e) {
            log.warn("[STUDY] 订阅设备事件失败：{}", e.getMessage());
        }
    }

    private void onEvent(String topic, String payload) {
        try {
            JsonNode node = json.readTree(payload);
            String event = node.path("event").asText("");
            // 扫描完成（STUDY_RECON）只用来补链路时点；报告计时看 STUDY_COMPLETE
            if (!"STUDY_COMPLETE".equals(event) && !"STUDY_RECON".equals(event)) {
                return;
            }
            String type = node.path("deviceType").asText("");
            if (!type.equals("ct") && !type.equals("mri") && !type.equals("dr") && !type.equals("ultrasound")) {
                return;
            }
            JsonNode data = node.path("data");
            // 手工扫描（无预约）没有检查号，不产生 HIS 结果
            if (data.path("manual").asBoolean(false) || data.path("accessionNumber").asText("").isBlank()) {
                log.debug("[STUDY] 手工扫描完成，不进入报告队列：{}", node.path("deviceId").asText(""));
                return;
            }
            received.increment();
            if ("STUDY_RECON".equals(event)) {
                simService.onStudyRecon(data);
            } else {
                simService.onStudyComplete(data);
            }
        } catch (Exception e) {
            log.warn("[STUDY] 事件处理失败 {}：{}", topic, e.getMessage());
        }
    }

    /** 接入计数，供观察台核对"设备扫完的单有没有进报告队列"。 */
    public long received() {
        return received.sum();
    }
}
