package com.cs.simlab.device.device;

import com.cs.simlab.device.config.DevicePlatformProperties;
import com.fasterxml.jackson.databind.JsonNode;
import org.eclipse.paho.client.mqttv3.MqttException;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;

/**
 * UPS / 柴油发电机 / 低压配电柜。
 * <p>
 * 市电正常时它只是"负载率 + 机柜温度"两个读数；真正有价值的是市电中断那一刻：
 * 后备电池开始放电、续航倒计时、负载率抬升。市电恢复后回充。
 */
public class PowerCabinetDevice extends DeviceRuntime {

    private final String location;
    private final int capacityKw;

    private final double mainsLostProb;

    private boolean mainsOk = true;
    private long mainsLostUntil;
    private double batteryLevel = 100;
    private int loadPct;
    private double cabinetTemp;
    private int runtimeMin;
    private boolean lowBatteryNotified;

    public PowerCabinetDevice(DevicePlatformProperties props, ScheduledExecutorService scheduler,
                              String id, String location, long intervalMs, int capacityKw) throws MqttException {
        super(props, scheduler, "power", id, intervalMs);
        this.location = location;
        this.capacityKw = capacityKw;
        this.mainsLostProb = probPerTick(0.5, true, props.getFaultScale());
        this.loadPct = 35 + rnd.nextInt(25);
        this.cabinetTemp = 27 + gaussian() * 1.5;
        this.runtimeMin = 30;
        declarePower("mains_backup", "市电+后备电池");
    }

    @Override
    protected Map<String, Object> statusExtra() {
        Map<String, Object> m = new LinkedHashMap<>(super.statusExtra());
        m.put("location", location);
        m.put("capacityKw", capacityKw);
        return m;
    }

    @Override
    public Integer batteryPct() {
        return (int) Math.round(batteryLevel);
    }

    @Override
    protected void step() {
        long now = System.currentTimeMillis();

        if (mainsOk && chance(mainsLostProb)) {
            mainsLostUntil = now + rnd.nextLong(60_000, 180_000);
            publishEvent("POWER_LOST", "市电中断，转后备电池供电", 2);
        }
        if (!mainsOk && now > mainsLostUntil) {
            publishEvent("POWER_BACK", "市电恢复，后备电池回充", 1);
            mainsOk = true;
            lowBatteryNotified = false;
        }
        boolean onBattery = !mainsOk;

        if (onBattery) {
            // 放电：每 tick 消耗，续航按剩余电量折算
            double perTick = 100.0 / (capacityKw * 0.6 * 60 / (intervalMs / 1000.0));
            batteryLevel = Math.max(0, batteryLevel - perTick);
            runtimeMin = (int) Math.round(batteryLevel / 100.0 * capacityKw * 0.6);
            if (!lowBatteryNotified && batteryLevel < 50) {
                lowBatteryNotified = true;
                publishEvent("UPS_BATTERY_LOW", "后备电池剩余低于 50%，续航不足", 3);
            }
        } else {
            batteryLevel = Math.min(100, batteryLevel + 0.5);
            runtimeMin = 30;
        }

        loadPct = Math.max(10, Math.min(95, loadPct + (int) Math.round(gaussian() * 1.5) + (onBattery ? 5 : 0)));
        cabinetTemp += 0.1 * ((onBattery ? 34 : 28) - cabinetTemp) + gaussian() * 0.2;

        boolean loadHigh = loadPct > 85;
        if (loadHigh && chance(probPerTick(0.2, true, props.getEventScale()))) {
            publishEvent("LOAD_HIGH", String.format("负载率 %d%% 超过 85%% 告警线", loadPct), 2);
        }

        updateState(onBattery ? "ALARM" : "RUNNING");

        Map<String, Object> values = new LinkedHashMap<>();
        values.put("mainsOk", mainsOk);
        values.put("loadPct", loadPct);
        values.put("battery", (int) Math.round(batteryLevel));
        values.put("cabinetTempC", round1(cabinetTemp));
        values.put("runtimeMin", runtimeMin);
        publishTelemetry(values, onBattery ? "POWER_LOST" : null, onBattery ? 2 : null);
    }

    @Override
    protected void onCommand(JsonNode payload) {
        String requestId = payload.path("requestId").asText(null);
        publishAck(requestId, false, "配电设备不接受远程控制");
    }
}
