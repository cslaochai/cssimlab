package com.cs.simlab.device.consumer;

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
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * "HIS 视角"的消费端：只订阅、只读，用来验证"设备发出去的数据，HIS 到底能拿到什么"。
 * 启动时加 --cs-platform.role=consumer 即可切换成这个角色。
 */
@Component
@ConditionalOnProperty(prefix = "cs-platform", name = "role", havingValue = "consumer")
public class HisConsumerAgent {

    private static final Logger log = LoggerFactory.getLogger(HisConsumerAgent.class);

    private final DevicePlatformProperties props;
    private final ObjectMapper json = new ObjectMapper();
    private final Map<String, String> stateMap = new ConcurrentHashMap<>();
    private final Map<String, String> typeMap = new ConcurrentHashMap<>();
    private final AtomicLong total = new AtomicLong();
    private final AtomicLong anomalies = new AtomicLong();

    private MqttAsyncClient client;
    private ScheduledExecutorService reporter;

    public HisConsumerAgent(DevicePlatformProperties props) {
        this.props = props;
    }

    @PostConstruct
    public void start() throws Exception {
        client = new MqttAsyncClient(props.getBroker(),
                props.getClientIdPrefix() + "-consumer", new MemoryPersistence());
        client.setCallback(new MqttCallbackExtended() {
            @Override
            public void connectComplete(boolean reconnect, String serverURI) {
                log.info("HIS 消费端已连接 {}", serverURI);
            }

            @Override
            public void connectionLost(Throwable cause) {
                log.warn("HIS 消费端连接断开：{}", cause == null ? "unknown" : cause.getMessage());
            }

            @Override
            public void messageArrived(String topic, MqttMessage message) {
                handle(topic, new String(message.getPayload(), StandardCharsets.UTF_8));
            }

            @Override
            public void deliveryComplete(IMqttDeliveryToken token) {
            }
        });

        MqttConnectOptions options = new MqttConnectOptions();
        options.setCleanSession(true);
        options.setAutomaticReconnect(true);
        options.setMaxInflight(100);
        client.connect(options).waitForCompletion(10_000);

        String prefix = props.getTopicPrefix();
        client.subscribe(new String[]{
                prefix + "/+/+/telemetry",
                prefix + "/+/+/status",
                prefix + "/+/+/event",
                prefix + "/+/+/cmd/ack"
        }, new int[]{0, 1, 1, 1}).waitForCompletion(5_000);

        log.info("HIS 消费端已订阅 {}/+/+/*，开始接收设备数据", prefix);

        reporter = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "his-consumer-report");
            t.setDaemon(true);
            return t;
        });
        reporter.scheduleAtFixedRate(this::report, 10, 10, TimeUnit.SECONDS);
    }

    private void handle(String topic, String payload) {
        total.incrementAndGet();
        String[] p = topic.split("/");
        if (p.length < 5) {
            return;
        }
        String type = p[2];
        String id = p[3];
        String kind = p.length > 5 ? p[4] + "/" + p[5] : p[4];
        typeMap.put(id, type);

        try {
            JsonNode node = json.readTree(payload);
            switch (kind) {
                case "telemetry" -> {
                    List<String> issues = TelemetryValidator.validate(node);
                    if (!issues.isEmpty()) {
                        anomalies.incrementAndGet();
                        log.warn("[异常报文] {} {} 不可用：{}", type, id, String.join("；", issues));
                        return; // 脏数据不进入状态表，模拟网关侧的校验隔离
                    }
                    stateMap.put(id, node.path("state").asText("UNKNOWN"));
                }
                case "status" -> {
                    String st = node.path("state").asText("");
                    String prev = stateMap.put(id, st);
                    if (prev == null || !prev.equals(st)) {
                        log.info("状态 {} {} -> {}", type, id, st);
                    }
                }
                case "event" -> log.warn("事件 {} {} {}（{}）", type, id,
                        node.path("event").asText(), node.path("detail").asText());
                case "cmd/ack" -> log.info("指令回执 {} {} ok={} {}", type, id,
                        node.path("ok").asBoolean(), node.path("message").asText());
                default -> {
                }
            }
        } catch (Exception e) {
            log.warn("报文解析失败：{}", e.getMessage());
        }
    }

    private void report() {
        Map<String, Integer> online = new java.util.TreeMap<>();
        Map<String, Integer> alarms = new java.util.TreeMap<>();
        int offline = 0;
        for (Map.Entry<String, String> e : stateMap.entrySet()) {
            String type = typeMap.getOrDefault(e.getKey(), "unknown");
            String st = e.getValue();
            if ("OFFLINE".equals(st)) {
                offline++;
                continue;
            }
            online.merge(type, 1, Integer::sum);
            if ("ALARM".equals(st) || "BLOCKED".equals(st) || "OUT_OF_AREA".equals(st)
                    || "NEAR_EMPTY".equals(st) || "TAG_TAMPER".equals(st)) {
                alarms.merge(type, 1, Integer::sum);
            }
        }
        log.info("汇总：在线 {} 台 {}，告警 {}，离线 {}，累计收包 {} 条，异常报文 {} 条",
                stateMap.size() - offline, online, alarms, offline, total.get(), anomalies.get());
    }

    @PreDestroy
    public void stop() {
        if (reporter != null) {
            reporter.shutdownNow();
        }
        try {
            if (client != null) {
                client.disconnectForcibly(1_000, 1_000, false);
                client.close();
            }
        } catch (Exception ignored) {
        }
    }
}
