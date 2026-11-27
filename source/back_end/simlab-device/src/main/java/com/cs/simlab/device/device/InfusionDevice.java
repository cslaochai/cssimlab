package com.cs.simlab.device.device;

import com.cs.simlab.device.config.DevicePlatformProperties;
import com.fasterxml.jackson.databind.JsonNode;
import org.eclipse.paho.client.mqttv3.MqttException;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;

/**
 * ICU 输液泵：有执行器，能上报滴速/余量/阻塞，也能被 HIS 远程调速、停泵。
 * 液量按真实速率折算，阻塞/断电按概率随机发生；一瓶输完会等护士换瓶后继续，长期跑不会停。
 */
public class InfusionDevice extends DeviceRuntime {

    private final String bed;

    /** 事件强度按"每小时/每天几次"配，换算成本设备的每 tick 概率。 */
    private final double occlusionProb;
    private final double powerLossProb;

    private double rate;          // ml/h
    private double remaining;     // ml
    private double battery = 96;
    /** 接充电桩：不输液、电量回升；充满后回到 IDLE 等下一次申领。 */
    private boolean charging;
    private boolean lowNotified;
    private boolean emptyNotified;
    private boolean batteryDead;
    private long occludedUntil;
    private boolean occludedBefore;
    private boolean stopped;
    private boolean nearEmptyNotified;
    private boolean doneNotified;
    private long refillAt;

    public InfusionDevice(DevicePlatformProperties props, ScheduledExecutorService scheduler,
                          String id, String bed, double rate, double remaining) throws MqttException {
        super(props, scheduler, "infusion", id, props.getInfusionIntervalMs());
        this.bed = bed;
        this.rate = rate;
        this.remaining = remaining;
        this.battery = rnd.nextDouble(55, 99);
        this.occlusionProb = probPerTick(props.getInfusionOcclusionPerHour(), false, props.getEventScale());
        this.powerLossProb = probPerTick(props.getInfusionPowerLossPerDay(), true, props.getFaultScale());
    }

    @Override
    protected Map<String, Object> statusExtra() {
        Map<String, Object> m = new LinkedHashMap<>(super.statusExtra());
        m.put("bed", bed);
        m.put("capability", "rate_control");
        return m;
    }

    @Override
    protected void step() {
        long now = System.currentTimeMillis();
        double seconds = props.getInfusionIntervalMs() / 1000.0;

        if (!client.isConnected()) {
            return;
        }

        // 充电桩上的泵：不输液、电量回升，充满后待领用
        if (charging) {
            battery = Math.min(100, battery + props.getInfusionBatteryChargePerHour() * seconds / 3600.0);
            if (battery >= 99.5) {
                battery = 100;
                charging = false;
                lowNotified = false;
                updateState("IDLE");
                publishEvent("CHARGE_COMPLETE", "充电完成，电量 100%，可回共享池", 1);
            } else {
                updateState("CHARGING");
            }
            publishTelemetry(batteryMetrics(0), null, null);
            return;
        }

        // 断电：偶发，靠遗嘱通知 HIS，过一会儿自己上电重连
        if (chance(powerLossProb)) {
            powerLoss(rnd.nextInt(6, 20));
            return;
        }

        // 管路阻塞：输液中随机发生，处理完自动恢复
        if (occludedUntil < now && chance(occlusionProb)) {
            occludedUntil = now + rnd.nextLong(20_000, 90_000);
            publishEvent("OCCLUSION", "管路阻塞，泵已停止推进", 2);
        }
        boolean occluded = occludedUntil > now;
        if (occludedBefore && !occluded) {
            publishEvent("OCCLUSION_CLEARED", "阻塞解除，恢复输注", 1);
        }
        occludedBefore = occluded;

        // 液量下降：流量本身有 ±2% 波动，真实泵也有
        if (!stopped && !occluded && !batteryDead && remaining > 0) {
            double actualRate = rate * (1 + gaussian() * 0.02);
            remaining = Math.max(0, remaining - actualRate * seconds / 3600.0);
        }

        // 输完 → 等护士换瓶 → 继续（模拟连续运行）
        if (remaining <= 0) {
            if (!doneNotified) {
                doneNotified = true;
                publishEvent("INFUSION_DONE", "剩余液量耗尽，等待换瓶", 2);
                refillAt = now + rnd.nextLong(20_000, 60_000);
            }
        } else if (doneNotified && now > refillAt) {
            remaining = rnd.nextDouble(250, 500);
            doneNotified = false;
            nearEmptyNotified = false;
            publishEvent("BAG_REPLACED", String.format("护士已更换输液瓶，余量 %.0f ml", remaining), 1);
        }

        if (remaining > 0 && remaining <= 20 && !nearEmptyNotified) {
            nearEmptyNotified = true;
            publishEvent("NEAR_EMPTY", "剩余液量不足 20ml，请准备换瓶", 1);
        }

        // 电池按真实速率放电：未接市电时用内部电池，耗尽即停机（真实泵掉电会直接停泵）
        if (!batteryDead) {
            double drain = props.getInfusionBatteryDrainPerHour() * seconds / 3600.0;
            battery = Math.max(0, battery - drain);
            if (battery <= props.getInfusionLowBatteryPct() && !lowNotified) {
                lowNotified = true;
                publishEvent("BATTERY_LOW",
                        String.format("电量 %d%%，请准备换泵或送充电桩", (int) Math.round(battery)), 2);
            }
            if (battery <= 0 && !emptyNotified) {
                batteryDead = true;
                emptyNotified = true;
                publishEvent("BATTERY_EMPTY", "电池耗尽，泵已停机，输液中断", 3);
            }
        }

        String nextState;
        if (batteryDead) {
            nextState = "BATTERY_EMPTY";
        } else if (stopped) {
            nextState = "STOPPED";
        } else if (occluded) {
            nextState = "BLOCKED";
        } else if (remaining <= 0) {
            nextState = "DONE";
        } else if (remaining <= 20) {
            nextState = "NEAR_EMPTY";
        } else {
            nextState = "RUNNING";
        }
        updateState(nextState);

        boolean halted = occluded || stopped || batteryDead;
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("rate", halted ? 0 : (int) Math.round(rate));
        values.put("remainingMl", round1(remaining));
        values.put("battery", (int) Math.round(battery));
        values.put("occluded", occluded);

        publishTelemetry(values, occluded ? "OCCLUSION" : null, occluded ? 2 : null);
    }

    /** 只带电量/余量的遥测（充电时速率恒为 0）。 */
    private Map<String, Object> batteryMetrics(int rateNow) {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("rate", rateNow);
        values.put("remainingMl", round1(remaining));
        values.put("battery", (int) Math.round(battery));
        values.put("occluded", false);
        return values;
    }

    /** 强制把电量打到某个值：演示"这台泵用了很久"时用，低于阈值会立刻发低电告警。 */
    public synchronized void setBattery(double pct) {
        this.battery = Math.max(0, Math.min(100, pct));
        this.lowNotified = false;
        this.emptyNotified = false;
        this.batteryDead = false;
        this.stopped = false;
        if (battery <= props.getInfusionLowBatteryPct()) {
            lowNotified = true;
            publishEvent("BATTERY_LOW",
                    String.format("电量 %d%%，请准备换泵或送充电桩", (int) Math.round(battery)), 2);
        }
    }

    /** 换机下机：拔管后送充电桩，电量开始回升，充满再回共享池。 */
    public synchronized void swapOut(String reason) {
        if (charging) {
            return;
        }
        charging = true;
        stopped = true;
        batteryDead = false;
        occludedUntil = 0;
        publishEvent("SWAP_OUT", reason, 1);
        updateState("CHARGING");
    }

    public synchronized double batteryLevel() {
        return battery;
    }

    public boolean isCharging() {
        return charging;
    }

    public synchronized double rateValue() {
        return rate;
    }

    public synchronized double remainingValue() {
        return remaining;
    }

    public String bed() {
        return bed;
    }

    @Override
    protected void onCommand(JsonNode payload) {
        String requestId = payload.path("requestId").asText(null);
        String cmd = payload.path("cmd").asText("");
        double value = payload.path("value").asDouble(Double.NaN);
        log.info("{} 收到指令 {} = {}", id, cmd, value);

        switch (cmd) {
            case "SET_RATE" -> {
                if (Double.isNaN(value) || value <= 0 || value > props.getInfusionMaxRate()) {
                    publishAck(requestId, false, "速率超出允许范围 1~" + (int) props.getInfusionMaxRate() + " ml/h");
                    return;
                }
                rate = value;
                stopped = false;
                updateState("RUNNING");
                publishAck(requestId, true, "已调速至 " + (int) value + " ml/h");
            }
            case "STOP" -> {
                stopped = true;
                updateState("STOPPED");
                publishAck(requestId, true, "已停止输注");
            }
            case "RESUME" -> {
                stopped = false;
                updateState("RUNNING");
                publishAck(requestId, true, "已恢复输注");
            }
            default -> publishAck(requestId, false, "未知指令 " + cmd);
        }
    }
}



