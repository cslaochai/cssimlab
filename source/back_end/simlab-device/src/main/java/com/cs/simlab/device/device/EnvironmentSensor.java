package com.cs.simlab.device.device;

import com.cs.simlab.device.config.DevicePlatformProperties;
import com.fasterxml.jackson.databind.JsonNode;
import org.eclipse.paho.client.mqttv3.MqttException;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;

/**
 * 手术室/ICU/病区环境监测：温度、湿度、正压差、层流风速、门状态。
 * 压差是手术室硬指标（正压防污染），门一开就会掉。
 */
public class EnvironmentSensor extends DeviceRuntime {

    private final String room;
    private final String roomType;

    private double temp;
    private double humidity;
    private double pressurePa;
    private boolean doorOpen;
    private long doorUntil;
    private boolean doorNotified;
    private boolean pressureAlarm;

    public EnvironmentSensor(DevicePlatformProperties props, ScheduledExecutorService scheduler, String id,
                             String room, String roomType, long intervalMs) throws MqttException {
        super(props, scheduler, "env", id, intervalMs);
        this.room = room;
        this.roomType = roomType;
        this.temp = 22.5 + gaussian() * 0.5;
        this.humidity = 50 + gaussian() * 3;
        this.pressurePa = "手术室".equals(roomType) ? 15 + gaussian() * 2 : 3 + gaussian();
    }

    @Override
    protected Map<String, Object> statusExtra() {
        Map<String, Object> m = new LinkedHashMap<>(super.statusExtra());
        m.put("room", room);
        m.put("roomType", roomType);
        return m;
    }

    @Override
    protected void step() {
        long now = System.currentTimeMillis();
        if (doorUntil < now && chance(probPerTick(8, false, props.getEventScale()))) {
            doorUntil = now + rnd.nextLong(10_000, 45_000);
            publishEvent("DOOR_OPEN", "房间门开启", 1);
            doorNotified = true;
        }
        if (doorNotified && doorUntil < now) {
            doorNotified = false;
            publishEvent("DOOR_CLOSED", "房间门关闭", 1);
        }
        doorOpen = doorUntil > now;

        double targetTemp = 22.5;
        double targetPressure = "手术室".equals(roomType) ? 15 : 3;
        if (doorOpen) {
            targetPressure = targetPressure * 0.35;
        }
        temp += 0.1 * (targetTemp - temp) + gaussian() * 0.15;
        humidity += 0.1 * (50 - humidity) + gaussian() * 0.6;
        pressurePa += 0.15 * (targetPressure - pressurePa) + gaussian() * 0.4;

        // 压差不足 5Pa 且持续，报过滤器/风机问题；手术室更严
        double minPressure = "手术室".equals(roomType) ? 8 : 1;
        boolean low = pressurePa < minPressure && !doorOpen;
        if (low && !pressureAlarm) {
            pressureAlarm = true;
            publishEvent("PRESSURE_LOW", String.format("压差 %.1fPa 低于下限 %.0fPa", pressurePa, minPressure), 2);
        } else if (!low && pressureAlarm) {
            pressureAlarm = false;
            publishEvent("PRESSURE_RECOVER", "压差恢复正常", 1);
        }
        updateState(pressureAlarm ? "ALARM" : "RUNNING");

        Map<String, Object> values = new LinkedHashMap<>();
        values.put("temp", round1(temp));
        values.put("humidity", (int) Math.round(humidity));
        values.put("pressurePa", round1(pressurePa));
        values.put("door", doorOpen ? "OPEN" : "CLOSED");
        values.put("airVelocity", round2(0.28 + Math.abs(gaussian()) * 0.05));

        publishTelemetry(values, pressureAlarm ? "PRESSURE_LOW" : null, pressureAlarm ? 2 : null);
    }

    @Override
    protected void onCommand(JsonNode payload) {
        publishAck(payload.path("requestId").asText(null), false, "环境监测终端不支持远程控制");
    }
}
