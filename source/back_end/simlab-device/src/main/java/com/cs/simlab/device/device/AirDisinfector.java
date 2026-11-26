package com.cs.simlab.device.device;

import com.cs.simlab.device.config.DevicePlatformProperties;
import com.fasterxml.jackson.databind.JsonNode;
import org.eclipse.paho.client.mqttv3.MqttException;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;

/**
 * 空气消毒机 / 紫外线灯：运行状态、累计灯管小时、滤网寿命、房间是否有人、上次消毒完成时间。
 * 感控要看的是「这台机到底有没有按规定时长在跑」，以及灯管/滤网到寿要提前换。
 */
public class AirDisinfector extends DeviceRuntime {

    private final String room;
    private final int lampLifeHours;

    private boolean running;
    private double lampHours;
    private int filterPct;
    private boolean occupied;
    private long lastCycleAt;
    private boolean filterWarned;
    private boolean lampWarned;

    public AirDisinfector(DevicePlatformProperties props, ScheduledExecutorService scheduler, String id,
                          String room, long intervalMs) throws MqttException {
        super(props, scheduler, "uv", id, intervalMs);
        this.room = room;
        this.lampLifeHours = 8000;
        this.lampHours = rnd.nextDouble(1200, 5200);
        this.filterPct = (int) rnd.nextDouble(25, 90);
        this.running = rnd.nextBoolean();
        this.lastCycleAt = System.currentTimeMillis() - rnd.nextLong(0, 3_600_000);
    }

    @Override
    protected Map<String, Object> statusExtra() {
        Map<String, Object> m = new LinkedHashMap<>(super.statusExtra());
        m.put("room", room);
        m.put("lampLifeHours", lampLifeHours);
        return m;
    }

    @Override
    protected void step() {
        long now = System.currentTimeMillis();

        // 房间有人时机器必须停（紫外线不能照人），这是硬联锁。
        // 人员进出是慢变化，不能每个采样点各掷一次骰子，否则会疯狂起停。
        if (occupied) {
            occupied = !chance(0.35);
        } else {
            occupied = chance(0.45);
        }
        if (occupied && running) {
            running = false;
            publishEvent("CYCLE_ABORTED", "房间有人，消毒中断", 1);
        }
        if (!occupied && !running && chance(0.4)) {
            running = true;
            lastCycleAt = now;
            publishEvent("CYCLE_STARTED", "开始消毒，预计 60 分钟", 1);
        }
        if (running && now - lastCycleAt > 60 * 60_000L) {
            running = false;
            publishEvent("CYCLE_COMPLETE", "消毒完成，累计运行 60 分钟", 1);
        }

        if (running) {
            lampHours += intervalMs / 3_600_000.0;
        }
        if (running && chance(0.002)) {
            filterPct = Math.max(0, filterPct - 1);
        }

        if (lampHours > lampLifeHours * 0.9 && !lampWarned) {
            lampWarned = true;
            publishEvent("LAMP_NEED_REPLACE", String.format("灯管已累计 %.0f 小时，接近 %d 小时寿命", lampHours, lampLifeHours), 2);
        }
        if (filterPct < 20 && !filterWarned) {
            filterWarned = true;
            publishEvent("FILTER_LOW", "滤网剩余 " + filterPct + "%，请更换", 2);
        }

        updateState(lampWarned || filterWarned ? "ALARM" : (running ? "RUNNING" : "IDLE"));

        Map<String, Object> values = new LinkedHashMap<>();
        values.put("running", running);
        values.put("lampHours", round1(lampHours));
        values.put("filterPct", filterPct);
        values.put("occupied", occupied);
        values.put("lastCycleAt", new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new java.util.Date(lastCycleAt)));

        String code = lampWarned ? "LAMP_NEED_REPLACE" : (filterWarned ? "FILTER_LOW" : null);
        publishTelemetry(values, code, code == null ? null : 2);
    }

    @Override
    protected void onCommand(JsonNode payload) {
        String cmd = payload.path("cmd").asText("");
        if ("START".equals(cmd) && !occupied) {
            running = true;
            lastCycleAt = System.currentTimeMillis();
            publishStatus("RUNNING");
            publishAck(payload.path("requestId").asText(null), true, "已开始消毒");
        } else if ("STOP".equals(cmd)) {
            running = false;
            publishStatus("IDLE");
            publishAck(payload.path("requestId").asText(null), true, "已停止");
        } else {
            publishAck(payload.path("requestId").asText(null), false, "房间有人或指令不支持");
        }
    }
}
