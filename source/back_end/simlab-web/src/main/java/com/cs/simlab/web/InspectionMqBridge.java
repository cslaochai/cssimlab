package com.cs.simlab.web;

import com.cs.simlab.biz.config.BizSimProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 检查链路的 MQ 接入（EMQX）。
 *
 * <p>替代原来的双向 REST：HIS 缴费/签到只往 {@code his/sim/exam/task} 发一条消息，
 * 本侧订阅后进排队引擎；排完队把所见结论发到 {@code his/sim/exam/result}，HIS 自己订阅回填。
 * 好处是 HIS 不需要知道仿真平台地址，仿真平台重启也不影响 HIS 建单、签到。
 *
 * <p>消息口径与 HIS 端 {@code SimlabMqBridge} 一致：
 * 任务 {@code {msgId,event,ts,data}}；结果 {@code {msgId,ts,data}}。
 */
@Component
public class InspectionMqBridge {

    private static final Logger log = LoggerFactory.getLogger(InspectionMqBridge.class);

    private final BizSimProperties props;
    private final ObjectMapper objectMapper;
    private final ObjectProvider<InspectionSimService> simServiceProvider;
    /** 到检后按项目类型把检查号派到影像设备（DICOM MWL 等价）。 */
    private final MwlDispatcher mwlDispatcher;

    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "inspection-mq-worker");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean closing = new AtomicBoolean(false);

    private MqttAsyncClient client;

    public InspectionMqBridge(BizSimProperties props, ObjectMapper objectMapper,
                              ObjectProvider<InspectionSimService> simServiceProvider,
                              MwlDispatcher mwlDispatcher) {
        this.props = props;
        this.objectMapper = objectMapper;
        this.simServiceProvider = simServiceProvider;
        this.mwlDispatcher = mwlDispatcher;
    }

    private BizSimProperties.InspectionSim cfg() {
        return props.getInspectionSim();
    }

    private boolean mqEnabled() {
        return cfg().isEnabled() && "mq".equalsIgnoreCase(cfg().getTransport());
    }

    @PostConstruct
    public void init() {
        if (!mqEnabled()) {
            log.info("检查仿真 MQ 未启用（transport={}），任务/结果仍走 REST", cfg().getTransport());
            return;
        }
        worker.execute(this::connectLoop);
    }

    private void connectLoop() {
        int attempt = 0;
        while (!closing.get()) {
            try {
                ensureClient();
                MqttConnectOptions opts = new MqttConnectOptions();
                opts.setCleanSession(true);
                opts.setAutomaticReconnect(false);
                opts.setConnectionTimeout(10);
                opts.setKeepAliveInterval(30);
                client.connect(opts).waitForCompletion(10_000);
                client.subscribe(cfg().getMqTaskTopic(), cfg().getMqQos()).waitForCompletion(5_000);
                log.info("检查仿真 MQ 已连接 {}，订阅任务主题 {}", cfg().getMqBroker(), cfg().getMqTaskTopic());
                return;
            } catch (Exception e) {
                attempt++;
                long delay = Math.min(30, attempt * 2L);
                log.warn("检查仿真 MQ 连接失败（第 {} 次）：{}，{} 秒后重试", attempt, e.getMessage(), delay);
                sleep(delay);
            }
        }
    }

    private void ensureClient() throws Exception {
        if (client != null) {
            return;
        }
        synchronized (this) {
            if (client != null) {
                return;
            }
            client = new MqttAsyncClient(cfg().getMqBroker(),
                    cfg().getMqClientId() + "-" + System.currentTimeMillis() % 10000,
                    new MemoryPersistence());
            client.setCallback(new MqttCallbackExtended() {
                @Override
                public void connectComplete(boolean reconnect, String serverURI) {
                    if (reconnect) {
                        try {
                            client.subscribe(cfg().getMqTaskTopic(), cfg().getMqQos()).waitForCompletion(5_000);
                            log.info("检查仿真 MQ 重连成功，重新订阅 {}", cfg().getMqTaskTopic());
                        } catch (Exception e) {
                            log.warn("检查仿真 MQ 重连后订阅失败：{}", e.getMessage());
                        }
                    }
                }

                @Override
                public void connectionLost(Throwable cause) {
                    log.warn("检查仿真 MQ 断开：{}", cause == null ? "unknown" : cause.getMessage());
                    if (!closing.get()) {
                        worker.execute(InspectionMqBridge.this::reconnect);
                    }
                }

                @Override
                public void messageArrived(String topic, MqttMessage message) {
                    String payload = new String(message.getPayload(), StandardCharsets.UTF_8);
                    worker.execute(() -> handleTask(payload));
                }

                @Override
                public void deliveryComplete(IMqttDeliveryToken token) {
                }
            });
        }
    }

    private void reconnect() {
        int attempt = 0;
        while (!closing.get()) {
            try {
                if (client != null && client.isConnected()) {
                    return;
                }
                ensureClient();
                MqttConnectOptions opts = new MqttConnectOptions();
                opts.setCleanSession(true);
                opts.setAutomaticReconnect(false);
                opts.setConnectionTimeout(10);
                client.connect(opts).waitForCompletion(10_000);
                client.subscribe(cfg().getMqTaskTopic(), cfg().getMqQos()).waitForCompletion(5_000);
                log.info("检查仿真 MQ 重连成功");
                return;
            } catch (Exception e) {
                attempt++;
                long delay = Math.min(30, attempt * 3L);
                log.warn("检查仿真 MQ 重连失败（第 {} 次）：{}", attempt, e.getMessage());
                sleep(delay);
            }
        }
    }

    /** 处理 HIS 下发的任务：ASSIGNED 留存快照，ARRIVED 开始排队。 */
    private void handleTask(String payload) {
        try {
            JsonNode root = objectMapper.readTree(payload);
            String event = root.path("event").asText("");
            JsonNode data = root.has("data") && root.get("data").isObject() ? root.get("data") : root;
            InspectionSimService svc = simServiceProvider.getObject();
            if ("ARRIVED".equalsIgnoreCase(event)) {
                svc.arrive(data);
                // 到检即排机：检查号下发成设备工作列表，设备随后扫的就是这一单
                try {
                    mwlDispatcher.dispatch(data);
                } catch (Exception e) {
                    log.warn("工作列表派发异常：{}", e.getMessage());
                }
            } else if ("ASSIGNED".equalsIgnoreCase(event)) {
                svc.assign(data);
            } else {
                log.warn("检查任务事件未知，忽略：event={} payload={}", event, abbreviate(payload));
            }
        } catch (Exception e) {
            log.warn("检查任务处理失败：{} payload={}", e.getMessage(), abbreviate(payload));
        }
    }

    /** 发布检查结果；调用方按返回值决定是否标记成功 / 重试。 */
    public boolean publishResult(ObjectNode body) {
        if (!mqEnabled()) {
            return false;
        }
        try {
            ensureClient();
            if (!client.isConnected()) {
                log.warn("检查结果未发布：MQ 未连接 recordId={}", body.path("recordId").asLong());
                return false;
            }
            ObjectNode envelope = objectMapper.createObjectNode();
            envelope.put("msgId", java.util.UUID.randomUUID().toString());
            envelope.put("ts", System.currentTimeMillis());
            envelope.set("data", body);
            MqttMessage msg = new MqttMessage(objectMapper.writeValueAsBytes(envelope));
            msg.setQos(cfg().getMqQos());
            client.publish(cfg().getMqResultTopic(), msg);
            return true;
        } catch (Exception e) {
            log.warn("检查结果发布异常：{}", e.getMessage());
            return false;
        }
    }

    private static String abbreviate(String text) {
        return text == null || text.length() <= 200 ? text : text.substring(0, 200) + "...";
    }

    private static void sleep(long seconds) {
        try {
            Thread.sleep(seconds * 1000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @PreDestroy
    public void close() {
        closing.set(true);
        worker.shutdownNow();
        if (client != null) {
            try {
                client.disconnectForcibly(1_000, 1_000, false);
                client.close();
            } catch (Exception ignored) {
            }
        }
    }
}

