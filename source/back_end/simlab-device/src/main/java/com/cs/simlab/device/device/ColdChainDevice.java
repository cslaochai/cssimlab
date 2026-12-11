package com.cs.simlab.device.device;

import com.cs.simlab.device.config.DevicePlatformProperties;
import com.fasterxml.jackson.databind.JsonNode;
import org.eclipse.paho.client.mqttv3.MqttException;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;

 /**
 * 药品/疫苗冷藏柜温湿度监测器。
 * 物理过程用一阶惯性逼近：温度朝目标值慢慢走，叠加噪声；开门会让温度抬头，压缩机故障会让温度持续上冲。
 */
public class ColdChainDevice extends DeviceRuntime {

    private final String area;
    private final String cabinet;

    /** 事件强度按"每小时/每天几次"配，这里换算成本设备的每 tick 概率，只算一次。 */
    private final double doorProb;
    private final double faultProb;
    /** 超温上限：药房冰箱 8℃，血小板箱 24℃，血浆解冻箱 40℃，按设备用途区分。 */
    private final double maxTemp;
    private final String tempRange;

    private double temp;
    private double baseTemp;
    private double humidity;
    private long doorOpenUntil;
    private long compressorFaultUntil;
    private int overLimitTicks;
    private boolean alarmActive;
    private boolean doorEventSent;

    public ColdChainDevice(DevicePlatformProperties props, ScheduledExecutorService scheduler,
                           String id, String area, String cabinet, double baseTemp) throws MqttException {
        this(props, scheduler, id, area, cabinet, baseTemp, null);
    }

    /**
     * @param maxTempOverride 超温上限；null 时沿用配置里的药房冰箱上限（8℃）。
     *                        输血科的 4℃ 冰箱/22℃ 血小板箱/37℃ 血浆解冻箱必须显式给上限，
     *                        否则按 8℃ 判会把 22℃ 的正常读数当成持续超温。
     */
    public ColdChainDevice(DevicePlatformProperties props, ScheduledExecutorService scheduler,
                           String id, String area, String cabinet, double baseTemp,
                           Double maxTempOverride) throws MqttException {
        super(props, scheduler, "coldchain", id, props.getColdchainIntervalMs());
        this.area = area;
        this.cabinet = cabinet;
        this.baseTemp = baseTemp;
        this.maxTemp = maxTempOverride == null ? props.getColdchainMaxTemp() : maxTempOverride;
        this.tempRange = maxTempOverride == null
                ? String.format("<%.0f℃", this.maxTemp)
                : String.format("%.0f±%.0f℃", baseTemp, Math.max(1, this.maxTemp - baseTemp));
        this.doorProb = probPerTick(props.getColdchainDoorPerHour(), false, props.getEventScale());
        this.faultProb = probPerTick(props.getColdchainCompressorFaultPerDay(), true, props.getFaultScale());
        this.temp = baseTemp + gaussian() * 0.2;
        this.humidity = 50 + gaussian() * 3;
    }

    @Override
    protected Map<String, Object> statusExtra() {
        Map<String, Object> m = new LinkedHashMap<>(super.statusExtra());
        m.put("area", area);
        m.put("cabinet", cabinet);
        m.put("tempRange", tempRange);
        return m;
    }

    @Override
    public Map<String, Object> checkpoint() {
        Map<String, Object> cp = new LinkedHashMap<>(super.checkpoint());
        cp.put("temp", round1(temp));
        cp.put("baseTemp", round1(baseTemp));
        cp.put("humidity", round1(humidity));
        cp.put("doorOpenUntil", doorOpenUntil);
        cp.put("compressorFaultUntil", compressorFaultUntil);
        cp.put("overLimitTicks", overLimitTicks);
        cp.put("alarmActive", alarmActive);
        cp.put("doorEventSent", doorEventSent);
        return cp;
    }

    @Override
    public boolean restoreCheckpoint(Map<String, Object> cp) {
        if (cp == null || cp.isEmpty()) {
            return false;
        }
        try {
            this.temp = cpDbl(cp, "temp", this.temp);
            this.baseTemp = cpDbl(cp, "baseTemp", this.baseTemp);
            this.humidity = cpDbl(cp, "humidity", this.humidity);
            this.doorOpenUntil = cpLong(cp, "doorOpenUntil", this.doorOpenUntil);
            this.compressorFaultUntil = cpLong(cp, "compressorFaultUntil", this.compressorFaultUntil);
            this.overLimitTicks = cpInt(cp, "overLimitTicks", this.overLimitTicks);
            this.alarmActive = cpBool(cp, "alarmActive", this.alarmActive);
            this.doorEventSent = cpBool(cp, "doorEventSent", this.doorEventSent);
            return true;
        } catch (Exception e) {
            log.warn("{} 检查点恢复失败，按初始态上线", id, e);
            return false;
        }
    }

    @Override
    protected void step() {
        long now = System.currentTimeMillis();

        // 开门：真实药房里每天几十次，开门会让柜温短时抬头
        if (doorOpenUntil < now && chance(doorProb)) {
            doorOpenUntil = now + rnd.nextLong(20_000, 70_000);
            publishEvent("DOOR_OPEN", "柜门开启", 1);
            doorEventSent = true;
        }
        if (doorEventSent && doorOpenUntil < now) {
            doorEventSent = false;
            publishEvent("DOOR_CLOSED", "柜门关闭", 1);
        }

        // 压缩机故障：低频但致命，温度会一路爬升
        if (compressorFaultUntil < now && chance(faultProb)) {
            compressorFaultUntil = now + rnd.nextLong(60_000, 240_000);
            publishEvent("COMPRESSOR_FAULT", "压缩机异常，制冷能力下降", 2);
        }

        boolean doorOpen = doorOpenUntil > now;
        boolean faulted = compressorFaultUntil > now;

        double target = faulted ? baseTemp + 9 : (doorOpen ? baseTemp + 2.5 : baseTemp);
        // 一阶惯性 + 噪声：设备温度不会跳变
        temp += 0.12 * (target - temp) + gaussian() * 0.12;
        humidity += 0.1 * (52 - humidity) + gaussian() * 0.5;

        double max = maxTemp;
        if (temp > max) {
            overLimitTicks++;
        } else {
            overLimitTicks = 0;
        }

        // 连续两个采样点超限才报警：真实系统都做"持续超限"判定，避免开门瞬时抖动误报
        if (overLimitTicks >= 2 && !alarmActive) {
            alarmActive = true;
            publishEvent("TEMP_HIGH", String.format("柜温 %.1f℃ 超过 %.0f℃ 上限", temp, max), 2);
        } else if (alarmActive && temp < max - 0.5) {
            alarmActive = false;
            publishEvent("TEMP_RECOVER", "柜温回落至设定区间", 1);
        }

        updateState(alarmActive ? "ALARM" : "RUNNING");

        Map<String, Object> values = new LinkedHashMap<>();
        values.put("temp", round1(temp));
        values.put("humidity", (int) Math.round(Math.max(20, Math.min(85, humidity))));
        values.put("door", doorOpen ? "OPEN" : "CLOSED");
        values.put("power", "NORMAL");

        publishTelemetry(values, alarmActive ? "TEMP_HIGH" : null, alarmActive ? 2 : null);
    }

    @Override
    protected void onCommand(JsonNode payload) {
        String requestId = payload.path("requestId").asText(null);
        log.info("{} 收到指令（冷柜无可控执行器）：{}", id, payload);
        publishAck(requestId, false, "设备型号不支持远程控制");
    }
}



