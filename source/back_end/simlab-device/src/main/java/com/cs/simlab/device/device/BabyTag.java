package com.cs.simlab.device.device;

import com.cs.simlab.device.config.DevicePlatformProperties;
import com.fasterxml.jackson.databind.JsonNode;
import org.eclipse.paho.client.mqttv3.MqttException;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;

/**
 * 婴儿防盗腕带：与母亲腕带配对、所在区域、信号强度、防拆状态、电量。
 * 母婴配对丢失 / 越界 / 腕带被拆，都是要立刻响应的高危事件。
 */
public class BabyTag extends DeviceRuntime {

    private final String motherTag;
    private final String room;

    private String area;
    private int rssi;
    private int battery;
    private boolean tamper;
    private boolean matched = true;
    /** 低电只提醒一次，别每 5 秒往护士站刷一条。 */
    private boolean lowNotified;
    private boolean emptyNotified;
    /** 离开授权区域的起始时刻；抱婴外出是短暂行为，超过 OUT_MAX_MS 自动回房，避免演示里"一直躺在走廊" */
    private long outSince;
    private static final long OUT_MAX_MS = 90_000L;

    public BabyTag(DevicePlatformProperties props, ScheduledExecutorService scheduler, String id,
                   String motherTag, String room, long intervalMs) throws MqttException {
        super(props, scheduler, "baby", id, intervalMs);
        this.motherTag = motherTag;
        this.room = room;
        this.area = room;
        this.rssi = -55 - rnd.nextInt(0, 12);
        this.battery = (int) rnd.nextDouble(45, 95);
        declarePower("battery", "电池·换电");
    }

    @Override
    public Integer batteryPct() {
        return battery;
    }

    /** 现场换电池/换腕带：电量复位、配对与防拆状态重置。 */
    @Override
    public synchronized boolean replaceBattery(String operator) {
        battery = 100;
        lowNotified = false;
        emptyNotified = false;
        publishEvent("BATTERY_REPLACED",
                (operator == null ? "" : operator + " ") + "已更换腕带电池，电量恢复 100%", 1);
        return true;
    }

    /** 演示用：电量压到指定值，下一次上报触发换电提醒。 */
    public synchronized void setBattery(int pct) {
        this.battery = Math.max(0, Math.min(100, pct));
        this.lowNotified = false;
        this.emptyNotified = false;
    }

    @Override
    protected Map<String, Object> statusExtra() {
        Map<String, Object> m = new LinkedHashMap<>(super.statusExtra());
        m.put("motherTag", motherTag);
        m.put("room", room);
        return m;
    }

    @Override
    public Map<String, Object> checkpoint() {
        Map<String, Object> cp = new LinkedHashMap<>(super.checkpoint());
        cp.put("area", area);
        cp.put("rssi", rssi);
        cp.put("battery", battery);
        cp.put("tamper", tamper);
        cp.put("matched", matched);
        cp.put("lowNotified", lowNotified);
        cp.put("emptyNotified", emptyNotified);
        cp.put("outSince", outSince);
        return cp;
    }

    @Override
    public boolean restoreCheckpoint(Map<String, Object> cp) {
        if (cp == null || cp.isEmpty()) {
            return false;
        }
        try {
            this.area = cpStr(cp, "area", this.area);
            this.rssi = cpInt(cp, "rssi", this.rssi);
            this.battery = cpInt(cp, "battery", this.battery);
            this.tamper = cpBool(cp, "tamper", this.tamper);
            this.matched = cpBool(cp, "matched", this.matched);
            this.lowNotified = cpBool(cp, "lowNotified", this.lowNotified);
            this.emptyNotified = cpBool(cp, "emptyNotified", this.emptyNotified);
            this.outSince = cpLong(cp, "outSince", this.outSince);
            return true;
        } catch (Exception e) {
            log.warn("{} 检查点恢复失败，按初始态上线", id, e);
            return false;
        }
    }

    @Override
    protected void step() {
        // 抱婴外出/洗澡会短暂离开房间，超出病区就是越界；超过 OUT_MAX_MS 视为已回房（婴儿不会一直待在走廊）
        // 抱婴离开授权区是低频演示事件：约 6~7 小时一次，避免护士站被离区弹框反复打断。
        if (chance(probPerTick(0.15, false, props.getEventScale()))) {
            if (!area.equals(room)) {
                area = room;
                rssi = -55 - rnd.nextInt(0, 10);
                outSince = 0;
                publishEvent("RETURNED", "返回 " + room, 1);
            } else {
                String[] places = {"病区走廊", "护士站", "电梯厅", "门诊大厅"};
                area = places[rnd.nextInt(places.length)];
                rssi = -70 - rnd.nextInt(0, 15);
                outSince = System.currentTimeMillis();
                publishEvent("OUT_OF_AREA", "离开授权区域，当前位于 " + area, 3);
            }
        }
        if (!area.equals(room) && outSince > 0 && System.currentTimeMillis() - outSince > OUT_MAX_MS) {
            area = room;
            rssi = -55 - rnd.nextInt(0, 10);
            outSince = 0;
            publishEvent("RETURNED", "返回 " + room, 1);
        }

        if (chance(probPerTick(0.2, true, props.getFaultScale()))) {
            tamper = !tamper;
            if (tamper) {
                matched = false;
                publishEvent("TAG_TAMPER", "腕带被解开/剪断", 3);
                publishEvent("MATCH_LOST", "与母亲腕带 " + motherTag + " 配对丢失", 3);
            } else {
                matched = true;
                publishEvent("MATCH_RESTORED", "腕带重新佩戴，配对恢复", 1);
            }
        }

        battery = Math.max(0, battery - (chance(0.02) ? 1 : 0));
        if (battery <= 20 && !lowNotified) {
            lowNotified = true;
            publishEvent("LOW_BATTERY", "腕带电量 " + battery + "%，请护士更换腕带/电池", 2);
        }
        if (battery <= 2 && !emptyNotified) {
            emptyNotified = true;
            publishEvent("BATTERY_EMPTY", "腕带电量耗尽，定位与配对已失效", 3);
        }

        boolean out = !area.equals(room);
        updateState(tamper || out ? "ALARM" : "RUNNING");

        Map<String, Object> values = new LinkedHashMap<>();
        values.put("area", area);
        values.put("rssi", rssi + rnd.nextInt(-2, 2));
        values.put("battery", battery);
        values.put("tamper", tamper);
        values.put("matchedWith", matched ? motherTag : null);

        String code = tamper ? "TAG_TAMPER" : (out ? "OUT_OF_AREA" : null);
        publishTelemetry(values, code, code == null ? null : 3);
    }

    @Override
    protected void onCommand(JsonNode payload) {
        publishAck(payload.path("requestId").asText(null), false, "防盗腕带不支持远程控制");
    }
}
