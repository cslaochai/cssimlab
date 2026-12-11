package com.cs.simlab.device.device;

import com.cs.simlab.device.config.DevicePlatformProperties;
import com.cs.simlab.device.event.DeviceEventSink;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken;
import org.eclipse.paho.client.mqttv3.MqttAsyncClient;
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 一台"设备"的运行时：独立连接、遗嘱、状态、上报、收指令。
 * 子类只管模拟物理过程（温度漂移、液量下降、位置移动），不关心 MQTT。
 */
public abstract class DeviceRuntime implements AutoCloseable {

    protected static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    protected final DevicePlatformProperties props;
    protected final ScheduledExecutorService scheduler;
    protected final ObjectMapper json = new ObjectMapper();
    protected final Logger log = LoggerFactory.getLogger(getClass());

    protected final String type;
    protected final String id;
    protected final String baseTopic;
    protected final long intervalMs;
    protected final MqttAsyncClient client;
    protected final AtomicInteger seq = new AtomicInteger();

    protected volatile String state = "ONLINE";
    protected volatile Map<String, Object> metrics = Map.of();
    protected volatile long lastReportMillis = System.currentTimeMillis();

    /** 台账移除后置位，tick 直接跳过，避免"设备已经不在 HIS 了还在造数"。 */
    private volatile boolean retired;

    /** 留痕回调：可空，未装配时设备事件只走 MQTT，不落 MySQL。 */
    protected DeviceEventSink eventSink;

    /**
     * 供电方式：mains 插电 / mains_backup 插电+后备电池 / battery 电池（换电） / battery_dock 电池（回桩充电）。
     * 它是设备的静态属性，落在台账/看板上，和"实时电量"一起看才能判断该不该派人去换电。
     */
    protected volatile String powerType = "mains";
    protected volatile String powerTypeLabel = "插电";

    protected DeviceRuntime(DevicePlatformProperties props, ScheduledExecutorService scheduler, String type, String id, long intervalMs)
            throws MqttException {
        this.intervalMs = intervalMs;
        this.props = props;
        this.scheduler = scheduler;
        this.type = type;
        this.id = id;
        this.baseTopic = props.getTopicPrefix() + "/" + type + "/" + id;
        long baseSeed = props.getSeed();
        // 种子固定时可复现；每台设备再用 id 派生一条独立流，互不干扰
        this.rnd = new Random(baseSeed == 0 ? System.nanoTime() : baseSeed + 31L * id.hashCode());
        this.client = new MqttAsyncClient(props.getBroker(),
                props.getClientIdPrefix() + "-" + type + "-" + id, new MemoryPersistence());
        this.client.setCallback(new MqttCallbackExtended() {
            @Override
            public void connectComplete(boolean reconnect, String serverURI) {
                log.info("{} 已{} {}", id, reconnect ? "重连" : "连接", serverURI);
                publishStatus(state);
            }

            @Override
            public void connectionLost(Throwable cause) {
                log.warn("{} 连接断开：{}", id, cause == null ? "unknown" : cause.getMessage());
                scheduleReconnect(1);
            }

            @Override
            public void messageArrived(String topic, MqttMessage message) {
                try {
                    JsonNode node = json.readTree(new String(message.getPayload(), StandardCharsets.UTF_8));
                    onCommand(node);
                } catch (Exception e) {
                    log.warn("{} 指令解析失败：{}", id, e.getMessage());
                }
            }

            @Override
            public void deliveryComplete(IMqttDeliveryToken token) {
            }
        });
    }

    /** 建立连接：遗嘱设为"离线"，这样设备断电后订阅方立刻知道。 */
    public void connect() throws MqttException {
        client.connect(connectOptions()).waitForCompletion(10_000);
        subscribeCommand();
        publishStatus(state);
    }

    private MqttConnectOptions connectOptions() {
        MqttConnectOptions o = new MqttConnectOptions();
        o.setCleanSession(true);
        o.setAutomaticReconnect(false);
        o.setConnectionTimeout(10);
        o.setKeepAliveInterval(30);
        // 高频上报必须放开在途条数，否则发送线程会被堵死
        o.setMaxInflight(50);
        o.setWill(baseTopic + "/status", statusBytes("OFFLINE"), 1, true);
        return o;
    }

    private void subscribeCommand() {
        try {
            client.subscribe(baseTopic + "/cmd", 1).waitForCompletion(3_000);
        } catch (Exception e) {
            log.warn("{} 订阅指令主题失败：{}", id, e.getMessage());
        }
    }

    private void scheduleReconnect(int attempt) {
        if (attempt > 20) {
            log.error("{} 重连放弃（已尝试 {} 次）", id, attempt);
            return;
        }
        long delay = Math.min(30, attempt * 3L);
        scheduler.schedule(() -> {
            try {
                client.connect(connectOptions()).waitForCompletion(10_000);
                subscribeCommand();
                publishStatus(state);
                log.info("{} 重连成功（第 {} 次）", id, attempt);
            } catch (Exception e) {
                log.warn("{} 重连失败（第 {} 次）：{}", id, attempt, e.getMessage());
                scheduleReconnect(attempt + 1);
            }
        }, delay, TimeUnit.SECONDS);
    }

    /** 模拟断电：断开 → 遗嘱报 OFFLINE → 指定秒后自动重连。 */
    protected void powerLoss(int offlineSeconds) {
        log.info("{} 模拟断电，主动断开连接", id);
        state = "OFFLINE";
        try {
            client.disconnectForcibly(2_000, 2_000, false);
        } catch (Exception ignored) {
        }
        scheduler.schedule(() -> {
            try {
                client.connect(connectOptions()).waitForCompletion(10_000);
                subscribeCommand();
                log.info("{} 重新上电连接成功", id);
            } catch (Exception e) {
                log.warn("{} 重新上电失败：{}", id, e.getMessage());
                scheduleReconnect(2);
            }
        }, offlineSeconds, TimeUnit.SECONDS);
    }

    /**
     * 台账里已经没有这台设备（停用/报废/删除）：停止上报并下线。
     * HIS 侧不再收到报文，按最后上报时间自然判为离线——不在这里编造"设备仍在"的状态。
     */
    public void retire(String reason) {
        if (retired) {
            return;
        }
        retired = true;
        log.info("{} 已从 HIS 台账移除（{}），停止上报并下线", id, reason);
        try {
            publishStatus("OFFLINE");
        } catch (Exception ignored) {
            // 发布失败不影响下线本身
        }
        close();
    }

    public boolean isRetired() {
        return retired;
    }

    /** 每次调度执行一次物理过程，内部负责发遥测。异常不能让线程死掉。 */
    public final void tick() {
        if (retired) {
            return;
        }
        try {
            step();
            lastReportMillis = System.currentTimeMillis();
        } catch (Exception e) {
            log.error("{} 模拟步进异常：{}", id, e.getMessage(), e);
        }
    }

    protected abstract void step();

    protected abstract void onCommand(JsonNode payload);

    protected void publishTelemetry(Map<String, Object> values, String alarmCode, Integer alarmLevel) {
        // 报文结构不做任何篡改：设备上报的永远是完整、可解析的报文，
        // "异常"只体现在数值本身（超温、血氧低、血压高），由各设备的物理模型产生
        Map<String, Object> env = new LinkedHashMap<>();
        env.put("ts", now());
        env.put("seq", seq.incrementAndGet());
        env.put("deviceId", id);
        env.put("deviceType", type);
        env.put("state", state);
        env.put("metrics", values);
        if (alarmCode != null) {
            Map<String, Object> alarm = new LinkedHashMap<>();
            alarm.put("code", alarmCode);
            alarm.put("level", alarmLevel);
            env.put("alarm", alarm);
        }
        metrics = values;
        publish(baseTopic + "/telemetry", env, 0, false);
    }

    protected void publishEvent(String code, String detail, int level) {
        publishEvent(code, detail, level, null);
    }

    /** 事件带业务明细（如取药记录、被取药名与数量）。 */
    protected void publishEvent(String code, String detail, int level, Map<String, Object> extra) {
        Map<String, Object> env = new LinkedHashMap<>();
        env.put("ts", now());
        env.put("deviceId", id);
        env.put("deviceType", type);
        env.put("event", code);
        env.put("level", level);
        env.put("detail", detail);
        if (extra != null) {
            env.put("data", extra);
        }
        publish(baseTopic + "/event", env, 1, false);
        log.info("{} 上报事件 {}：{}", id, code, detail);
        if (eventSink != null) {
            try {
                eventSink.onDeviceEvent(id, type, businessRefNo(), locationLabel(),
                        code, level, detail, extra);
            } catch (Exception ignored) {
                // 留痕失败不阻断设备上报
            }
        }
    }

    /** 装配留痕回调（由设备引擎在创建设备后统一注入）。 */
    public void setEventSink(DeviceEventSink sink) {
        this.eventSink = sink;
    }

    /** 关联业务单号（机器人配送单等）；无则返回 null。 */
    public String businessRefNo() {
        return null;
    }

    /** 位置/床位/座位标签，供留痕层反查在途业务实例；无则返回 null。 */
    public String locationLabel() {
        return null;
    }

    protected void publishStatus(String s) {
        state = s;
        publish(baseTopic + "/status", statusMap(s), 1, true);
    }

    /** 状态变化时同步刷新 retained 状态，订阅方重连也能看到最新值。 */
    protected void updateState(String s) {
        if (!s.equals(state)) {
            publishStatus(s);
        }
    }

    protected void publishAck(String requestId, boolean ok, String message) {
        Map<String, Object> env = new LinkedHashMap<>();
        env.put("requestId", requestId);
        env.put("deviceId", id);
        env.put("ok", ok);
        env.put("message", message);
        env.put("ts", now());
        publish(baseTopic + "/cmd/ack", env, 1, false);
        log.info("{} 指令回执 {}：{}", id, ok ? "成功" : "失败", message);
    }

    private Map<String, Object> statusMap(String s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ts", now());
        m.put("deviceId", id);
        m.put("deviceType", type);
        m.put("state", s);
        m.putAll(statusExtra());
        return m;
    }

    private byte[] statusBytes(String s) {
        try {
            return json.writeValueAsBytes(statusMap(s));
        } catch (Exception e) {
            return ("{\"state\":\"" + s + "\"}").getBytes(StandardCharsets.UTF_8);
        }
    }

    /** 状态里额外的静态属性（床位、所在科室、能力集等）。 */
    protected Map<String, Object> statusExtra() {
        return Map.of("fw", "1.0.4");
    }

    protected void publish(String topic, Object payload, int qos, boolean retained) {
        if (!client.isConnected()) {
            return;
        }
        try {
            MqttMessage m = new MqttMessage(json.writeValueAsBytes(payload));
            m.setQos(qos);
            m.setRetained(retained);
            if (log.isTraceEnabled()) {
                // 排障用：trace 级别把真正上线的那条报文原样打出来，核对"发出去的到底是什么"
                log.trace("→ {} {}", topic, new String(m.getPayload(), StandardCharsets.UTF_8));
            }
            client.publish(topic, m);
        } catch (Exception e) {
            log.warn("{} 发送失败 {}：{}", id, topic, e.getMessage());
        }
    }

    protected static String now() {
        return LocalDateTime.now().format(TS);
    }

    protected static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    protected static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    // ---- 检查点字段解析：restore 时按类型安全读回，缺省走默认值 ----

    protected static String cpStr(Map<String, Object> cp, String key) {
        return cpStr(cp, key, null);
    }

    protected static String cpStr(Map<String, Object> cp, String key, String def) {
        Object v = cp.get(key);
        return v == null ? def : String.valueOf(v);
    }

    protected static int cpInt(Map<String, Object> cp, String key, int def) {
        Object v = cp.get(key);
        return v instanceof Number n ? n.intValue() : def;
    }

    protected static long cpLong(Map<String, Object> cp, String key, long def) {
        Object v = cp.get(key);
        return v instanceof Number n ? n.longValue() : def;
    }

    protected static double cpDbl(Map<String, Object> cp, String key, double def) {
        Object v = cp.get(key);
        return v instanceof Number n ? n.doubleValue() : def;
    }

    protected static boolean cpBool(Map<String, Object> cp, String key, boolean def) {
        Object v = cp.get(key);
        if (v instanceof Boolean b) {
            return b;
        }
        return v == null ? def : Boolean.parseBoolean(String.valueOf(v));
    }

    /** 每个设备一条独立随机流：种子固定时，同一台设备的行为可复现。 */
    protected final Random rnd;

    protected double gaussian() {
        return rnd.nextGaussian();
    }

    protected boolean chance(double p) {
        return rnd.nextDouble() < p;
    }

    /**
     * 把"每小时/每天发生几次"换算成"每个采样周期发生的概率"。
     * 泊松过程近似：p = 1 - e^(-λ·dt)，λ 是每秒发生率。改采样频率不会改变告警频率。
     */
    protected double probPerTick(double eventsPerPeriod, boolean perDay, double scale) {
        double hours = perDay ? 24.0 : 1.0;
        double lambdaPerSecond = eventsPerPeriod * scale / (hours * 3600.0);
        double dt = intervalMs / 1000.0;
        return 1.0 - Math.exp(-lambdaPerSecond * dt);
    }

    public String getId() {
        return id;
    }

    public long getIntervalMs() {
        return intervalMs;
    }

    public String getType() {
        return type;
    }

    /**
     * 仿真阶段（机器人装货/配送/等梯/签收、检查设备扫描/重建中、输液泵输液中…）。
     * 对外状态 state 只有 IDLE/RUNNING/ALARM 三个值，看板要靠 phase 区分车到底在干什么。
     */
    public String phase() {
        return null;
    }

    /**
     * 续跑检查点：把"进程重启后能接着跑"的字段导出来，由留痕层落库。
     *
     * <p>默认只导出对外状态和当刻指标；有内部时序的设备（机器人、检查设备、输液泵）
     * 覆盖本方法，把阶段截止时间、节点、剩余液量等一起带上，重启才能原地续跑而不是从头发车。
     */
    public Map<String, Object> checkpoint() {
        Map<String, Object> cp = new LinkedHashMap<>();
        cp.put("state", state);
        cp.put("metrics", metrics);
        Integer pct = batteryPct();
        if (pct != null) {
            cp.put("battery", pct);
        }
        return cp;
    }

    /**
     * 按检查点恢复。默认恢复通用对外状态（state/metrics）；有内部时序的子类覆盖本方法，
     * 先调 super 再读回自己的阶段/余量/进度字段。返回 true 表示确实从检查点续跑。
     */
    public boolean restoreCheckpoint(Map<String, Object> checkpoint) {
        if (checkpoint == null || checkpoint.isEmpty()) {
            return false;
        }
        Object state = checkpoint.get("state");
        if (state != null) {
            this.state = String.valueOf(state);
        }
        Object metrics = checkpoint.get("metrics");
        if (metrics instanceof Map<?, ?> m) {
            this.metrics = new LinkedHashMap<>((Map<String, Object>) m);
        }
        return true;
    }

    /** 给 REST/监控用的实时快照。 */
    public Map<String, Object> snapshot() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("deviceId", id);
        m.put("deviceType", type);
        m.put("state", state);
        m.put("powerType", powerType);
        m.put("powerTypeLabel", powerTypeLabel);
        Integer pct = batteryPct();
        if (pct != null) {
            m.put("battery", pct);
        }
        m.put("metrics", metrics);
        m.put("lastReport", LocalDateTime.now().format(TS));
        return m;
    }

    /** 声明本设备的供电方式（子类构造时调用一次）。 */
    protected void declarePower(String code, String label) {
        this.powerType = code;
        this.powerTypeLabel = label;
    }

    /** 电池款剩余电量（%）；插电款返回 null——插电款没有"电量耗尽"这回事。 */
    public Integer batteryPct() {
        return null;
    }

    /** 电池款是否靠"换电"恢复（信标、腕带是；机器人是回桩充电，不是换电）。 */
    public boolean batteryReplaceable() {
        return "battery".equals(powerType);
    }

    /**
     * 现场换电/换标签：护士或设备科把新电池装上，设备侧电量复位、继续工作，绑定关系不动。
     * 只有电池款实现；插电款返回 false（插电款没电是"插座/停电"问题，不是换电池）。
     */
    public synchronized boolean replaceBattery(String operator) {
        return false;
    }

    @Override
    public void close() {
        try {
            client.disconnectForcibly(1_000, 1_000, false);
        } catch (Exception ignored) {
        }
        try {
            client.close();
        } catch (Exception ignored) {
        }
    }
}


