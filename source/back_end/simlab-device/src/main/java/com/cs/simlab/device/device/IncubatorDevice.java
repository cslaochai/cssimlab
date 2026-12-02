package com.cs.simlab.device.device;

import com.cs.simlab.device.config.DevicePlatformProperties;
import com.fasterxml.jackson.databind.JsonNode;
import org.eclipse.paho.client.mqttv3.MqttException;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;

/**
 * 婴儿暖箱 / 辐射保暖台。
 * <p>
 * 核心是箱温闭环：加热功率跟着设定值走，肤温略低于箱温。开门会让箱温短时下沉，
 * 加热失控（传感器漂移/功率失控）会让箱温一路超过 38℃ 触发超温。
 */
public class IncubatorDevice extends DeviceRuntime {

    private final String location;
    private final boolean radiant;

    private final double openProb;
    private final double overheatProb;

    private double setTemp;
    private double boxTemp;
    private double skinTemp;
    private double humidity;
    private int o2Conc;
    private long doorOpenUntil;
    private boolean doorEventSent;
    private long overheatUntil;
    private boolean overheatAlarm;

    public IncubatorDevice(DevicePlatformProperties props, ScheduledExecutorService scheduler,
                           String id, String location, long intervalMs, boolean radiant) throws MqttException {
        super(props, scheduler, "incubator", id, intervalMs);
        this.location = location;
        this.radiant = radiant;
        this.openProb = probPerTick(6, false, props.getEventScale());
        this.overheatProb = probPerTick(0.3, true, props.getFaultScale());
        this.setTemp = radiant ? 34.0 : 33.5;
        this.boxTemp = setTemp + gaussian() * 0.15;
        this.skinTemp = boxTemp - 0.4;
        this.humidity = 65 + gaussian() * 5;
        this.o2Conc = 21 + rnd.nextInt(10);
        declarePower("mains", "插电");
    }

    @Override
    protected Map<String, Object> statusExtra() {
        Map<String, Object> m = new LinkedHashMap<>(super.statusExtra());
        m.put("location", location);
        m.put("radiant", radiant);
        m.put("tempRange", "32~38℃");
        return m;
    }

    @Override
    protected void step() {
        long now = System.currentTimeMillis();

        if (doorOpenUntil < now && chance(openProb)) {
            doorOpenUntil = now + rnd.nextLong(15_000, 60_000);
            doorEventSent = true;
            publishEvent("DOOR_OPEN", "箱门开启（护理操作）", 1);
        }
        if (doorEventSent && doorOpenUntil < now) {
            doorEventSent = false;
            publishEvent("DOOR_CLOSED", "箱门关闭", 1);
        }

        if (overheatUntil < now && chance(overheatProb)) {
            overheatUntil = now + rnd.nextLong(120_000, 300_000);
            publishEvent("INCUBATOR_OVER_TEMP", "加热失控，箱温持续上升", 3);
        }

        boolean doorOpen = doorOpenUntil > now;
        boolean overheating = overheatUntil > now;

        double target = overheating ? 39.5 : (doorOpen ? setTemp - 1.2 : setTemp);
        // 一阶惯性：暖箱热容大，温度不会跳变
        boxTemp += 0.08 * (target - boxTemp) + gaussian() * 0.08;
        skinTemp += 0.1 * ((boxTemp - 0.4) - skinTemp) + gaussian() * 0.06;
        humidity += 0.08 * ((doorOpen ? 52 : 68) - humidity) + gaussian() * 0.4;

        boolean tooHot = boxTemp > 38.0;
        if (tooHot && !overheatAlarm) {
            overheatAlarm = true;
            publishEvent("INCUBATOR_OVER_TEMP", String.format("箱温 %.1f℃ 超过 38℃ 上限", boxTemp), 3);
        } else if (!tooHot && overheatAlarm && boxTemp < 37.4) {
            overheatAlarm = false;
            publishEvent("INCUBATOR_OVER_TEMP", "箱温回落至设定区间", 1);
        }

        updateState(overheatAlarm ? "ALARM" : "RUNNING");

        Map<String, Object> values = new LinkedHashMap<>();
        values.put("setTempC", round1(setTemp));
        values.put("skinTempC", round1(skinTemp));
        values.put("humidity", (int) Math.round(Math.max(40, Math.min(85, humidity))));
        values.put("o2Conc", o2Conc);
        values.put("door", doorOpen);
        values.put("running", true);
        publishTelemetry(values, overheatAlarm ? "INCUBATOR_OVER_TEMP" : null, overheatAlarm ? 3 : null);
    }

    @Override
    protected void onCommand(JsonNode payload) {
        String requestId = payload.path("requestId").asText(null);
        String action = payload.path("action").asText("");
        if ("setTemp".equals(action)) {
            setTemp = Math.max(28, Math.min(37, payload.path("value").asDouble(setTemp)));
            publishAck(requestId, true, "箱温设定为 " + setTemp + "℃");
            return;
        }
        publishAck(requestId, false, "不支持的指令：" + action);
    }
}
