package com.cs.simlab.device.device;

import com.cs.simlab.device.config.DevicePlatformProperties;
import com.fasterxml.jackson.databind.JsonNode;
import org.eclipse.paho.client.mqttv3.MqttException;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;

/**
 * 呼吸机 / 麻醉机。
 * <p>
 * 物理模型：通气参数围绕设定值小幅波动；三种故障各自独立发生——管路脱开会瞬间掉潮气量，
 * 气道压高表现为峰压爬升，气源压力低则是中心供氧压力掉到 250kPa 以下。故障持续一段时间后自行恢复，
 * 对应真实临床的"处理完再观察"。
 */
public class RespiratorDevice extends DeviceRuntime {

    private final String location;
    private final String mode;

    private final double disconnectProb;
    private final double pressureProb;
    private final double o2Prob;

    private int tidalVolume;
    private int respRate;
    private int peep;
    private int fio2;
    private double o2Supply;
    private double peakPressure;

    /** 当前故障码与解除时刻；无故障时 code 为 null。 */
    private String faultCode;
    private int faultLevel;
    private long faultUntil;

    public RespiratorDevice(DevicePlatformProperties props, ScheduledExecutorService scheduler,
                            String id, String location, long intervalMs, String mode) throws MqttException {
        super(props, scheduler, "respirator", id, intervalMs);
        this.location = location;
        this.mode = mode == null || mode.isBlank() ? "SIMV" : mode;
        this.disconnectProb = probPerTick(0.4, true, props.getFaultScale());
        this.pressureProb = probPerTick(0.8, true, props.getFaultScale());
        this.o2Prob = probPerTick(0.3, true, props.getFaultScale());
        this.tidalVolume = 420 + rnd.nextInt(100);
        this.respRate = 12 + rnd.nextInt(6);
        this.peep = 5;
        this.fio2 = 35 + rnd.nextInt(15);
        this.o2Supply = 360 + rnd.nextDouble(40);
        this.peakPressure = 18 + rnd.nextDouble(6);
        declarePower("mains_backup", "插电+后备电池");
    }

    @Override
    protected Map<String, Object> statusExtra() {
        Map<String, Object> m = new LinkedHashMap<>(super.statusExtra());
        m.put("location", location);
        m.put("mode", mode);
        return m;
    }

    @Override
    protected void step() {
        long now = System.currentTimeMillis();
        if (faultCode != null && now > faultUntil) {
            String recovered = faultCode;
            faultCode = null;
            if ("VENT_DISCONNECT".equals(recovered)) {
                publishEvent("VENT_DISCONNECT", "管路重新连接，通气恢复", 1);
            } else if ("O2_SUPPLY_LOW".equals(recovered)) {
                publishEvent("PRESSURE_RECOVER", "中心供氧压力恢复", 1);
            }
        }

        if (faultCode == null && chance(disconnectProb)) {
            start("VENT_DISCONNECT", "呼吸管路脱开，潮气量骤降", 3, 60_000, 180_000);
        } else if (faultCode == null && chance(pressureProb)) {
            start("AIRWAY_PRESSURE_HIGH", "气道峰压超过 35cmH2O", 2, 90_000, 240_000);
        } else if (faultCode == null && chance(o2Prob)) {
            start("O2_SUPPLY_LOW", "中心供氧压力低于 250kPa", 2, 60_000, 180_000);
        }

        double targetPeak = 20 + gaussian() * 1.5;
        double targetO2 = 380 + gaussian() * 8;
        if ("AIRWAY_PRESSURE_HIGH".equals(faultCode)) {
            targetPeak = 36 + rnd.nextDouble(8);
        } else if ("O2_SUPPLY_LOW".equals(faultCode)) {
            targetO2 = 200 + rnd.nextDouble(40);
        } else if ("VENT_DISCONNECT".equals(faultCode)) {
            targetPeak = 4 + rnd.nextDouble(3);
        }
        peakPressure += 0.3 * (targetPeak - peakPressure);
        o2Supply += 0.3 * (targetO2 - o2Supply);

        int actualTidal = "VENT_DISCONNECT".equals(faultCode) ? 0 : tidalVolume + (int) Math.round(gaussian() * 10);

        updateState(faultCode == null ? "RUNNING" : "ALARM");

        Map<String, Object> values = new LinkedHashMap<>();
        values.put("mode", mode);
        values.put("tidalVolumeMl", actualTidal);
        values.put("respRate", respRate);
        values.put("peepCmh2o", peep);
        values.put("fio2", fio2);
        values.put("peakPressureCmh2o", (int) Math.round(Math.max(0, peakPressure)));
        values.put("o2SupplyKpa", round1(o2Supply));
        values.put("minuteVolumeL", round1(actualTidal * respRate / 1000.0));
        publishTelemetry(values, faultCode, faultCode == null ? null : faultLevel);
    }

    private void start(String code, String detail, int level, long minMs, long maxMs) {
        faultCode = code;
        faultLevel = level;
        faultUntil = System.currentTimeMillis() + rnd.nextLong(minMs, maxMs);
        publishEvent(code, detail, level);
    }

    @Override
    protected void onCommand(JsonNode payload) {
        String requestId = payload.path("requestId").asText(null);
        String action = payload.path("action").asText("");
        if ("setFiO2".equals(action)) {
            fio2 = Math.max(21, Math.min(100, payload.path("value").asInt(fio2)));
            publishAck(requestId, true, "氧浓度已设置为 " + fio2 + "%");
            return;
        }
        publishAck(requestId, false, "不支持的指令：" + action);
    }
}
