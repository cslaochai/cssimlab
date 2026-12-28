package com.cs.simlab.device.device;

import com.cs.simlab.device.config.DevicePlatformProperties;
import com.fasterxml.jackson.databind.JsonNode;
import org.eclipse.paho.client.mqttv3.MqttException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;


/**
 * 医疗设备定位信标：由病区蓝牙/物联网网关回传"最近一次被哪个网关看到"。
 * 设备会被借走、推走、放错楼层，所以位置会随机变化，离开授权区域就是离位告警。
 */
public class AssetBeacon extends DeviceRuntime {

    private static final List<String> AREAS = List.of(
            "住院楼3F-消化内科病区", "住院楼4F-呼吸内科病区", "住院楼5F-心内科",
            "住院楼6F-ICU", "急诊楼1F-抢救室", "门诊楼3F-超声室", "门诊楼2F-内镜中心",
            "手术室3F-3间", "设备科库房", "住院楼2F-走廊");

    private final String assetName;
    private final String homeArea;

    private String area;
    private double battery;
    private int rssi;
    private boolean outNotified;
    private boolean lowBatteryNotified;

    /** 位置跳转强度按"每小时几次"配，换算成本设备的每 tick 概率。 */
    private final double moveProb;

    /** 已离位设备发生位置移动时，大概率是被送回授权区。 */
    private static final double RETURN_PROB = 0.9;

    /** 在授权区内发生一次位置上报变化时，只有小概率真的被带离，避免随机游走把一半设备洗成离位。 */
    private static final double LEAVE_PROB = 0.2;

    public AssetBeacon(DevicePlatformProperties props, ScheduledExecutorService scheduler,
                      String id, String assetName, String homeArea) throws MqttException {
        super(props, scheduler, "asset", id, props.getAssetIntervalMs());
        this.assetName = assetName;
        this.homeArea = homeArea;
        this.area = homeArea;
        this.battery = rnd.nextDouble(30, 99);
        this.rssi = -45 + rnd.nextInt(10);
        this.moveProb = probPerTick(props.getAssetMovePerHour(), false, props.getEventScale());
        declarePower("battery", "电池·换电");
    }

    @Override
    public Integer batteryPct() {
        return (int) Math.round(battery);
    }

    /** 现场换电池：电量复位，继续定位，绑定关系不动。 */
    @Override
    public synchronized boolean replaceBattery(String operator) {
        battery = 100;
        lowBatteryNotified = false;
        publishEvent("BATTERY_REPLACED",
                (operator == null ? "" : operator + " ") + "已更换信标电池，电量恢复 100%", 1);
        return true;
    }

    /** 演示用：把信标电量压到指定值，等下一次上报触发换电提醒。 */
    public synchronized void setBattery(double pct) {
        this.battery = Math.max(0, Math.min(100, pct));
        this.lowBatteryNotified = false;
    }

    @Override
    protected Map<String, Object> statusExtra() {
        Map<String, Object> m = new LinkedHashMap<>(super.statusExtra());
        m.put("assetName", assetName);
        m.put("homeArea", homeArea);
        return m;
    }

    @Override
    public Map<String, Object> checkpoint() {
        Map<String, Object> cp = new LinkedHashMap<>(super.checkpoint());
        cp.put("area", area);
        cp.put("battery", round1(battery));
        cp.put("rssi", rssi);
        cp.put("outNotified", outNotified);
        cp.put("lowBatteryNotified", lowBatteryNotified);
        return cp;
    }

    @Override
    public boolean restoreCheckpoint(Map<String, Object> cp) {
        if (cp == null || cp.isEmpty()) {
            return false;
        }
        try {
            this.area = cpStr(cp, "area", this.area);
            this.battery = cpDbl(cp, "battery", this.battery);
            this.rssi = cpInt(cp, "rssi", this.rssi);
            this.outNotified = cpBool(cp, "outNotified", this.outNotified);
            this.lowBatteryNotified = cpBool(cp, "lowBatteryNotified", this.lowBatteryNotified);
            return true;
        } catch (Exception e) {
            log.warn("{} 检查点恢复失败，按初始态上线", id, e);
            return false;
        }
    }

    @Override
    protected void step() {
        if (chance(moveProb)) {
            String next;
            boolean away = homeArea != null && !homeArea.equals(area);
            if (away) {
                // 已离位：被借走/推错楼层的设备最终会被送回授权区，否则全院子信标会被随机游走洗成一片离位
                next = chance(RETURN_PROB) ? homeArea : AREAS.get(rnd.nextInt(AREAS.size()));
            } else if (chance(LEAVE_PROB)) {
                next = AREAS.get(rnd.nextInt(AREAS.size()));
            } else {
                next = homeArea;
            }
            if (next != null && !next.equals(area)) {
                log.info("{} 位置变化：{} → {}", id, area, next);
                area = next;
                rssi = -50 + rnd.nextInt(25);
            }
        }

        boolean out = homeArea != null && !homeArea.equals(area);
        if (out && !outNotified) {
            outNotified = true;
            publishEvent("OUT_OF_AREA", "离开授权区域，当前位于 " + area, 2);
        } else if (!out && outNotified) {
            outNotified = false;
            publishEvent("RETURNED", "已归还至 " + homeArea, 1);
        }
        updateState(out ? "OUT_OF_AREA" : "IN_AREA");

        // 无源信标电池按"季度"计：每 15 秒掉 0.0002%，一天约 1.1%，别让演示跑一晚上就没电
        if (battery > 15) {
            battery -= 0.0002;
        } else if (!lowBatteryNotified) {
            lowBatteryNotified = true;
            publishEvent("LOW_BATTERY", "信标电量不足 15%，请更换电池", 1);
        }

        Map<String, Object> values = new LinkedHashMap<>();
        values.put("rssi", rssi + rnd.nextInt(-4, 4));
        values.put("battery", (int) Math.round(battery));
        values.put("area", area);
        values.put("gateway", "GW-" + area.substring(0, 3));

        publishTelemetry(values, out ? "OUT_OF_AREA" : null, out ? 2 : null);
    }

    @Override
    protected void onCommand(JsonNode payload) {
        String requestId = payload.path("requestId").asText(null);
        publishAck(requestId, false, "无源信标不支持远程控制");
    }
}



