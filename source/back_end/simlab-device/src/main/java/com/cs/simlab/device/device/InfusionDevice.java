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

        // 断电：偶发，靠遗嘱通知 HIS，过一会儿自己上电重连
        if (chance(powerLossProb)) {
            powerLoss(rnd.nextInt(6, 20));
            return;
        }
        if (!client.isConnected()) {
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
        if (!stopped && !occluded && remaining > 0) {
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

        if (battery > 12) {
            battery -= 0.01;
        } else if (chance(0.05)) {
            publishEvent("LOW_BATTERY", "泵电量低于 12%", 1);
        }

        String nextState;
        if (stopped) {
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

        Map<String, Object> values = new LinkedHashMap<>();
        values.put("rate", occluded || stopped ? 0 : (int) Math.round(rate));
        values.put("remainingMl", round1(remaining));
        values.put("battery", (int) Math.round(battery));
        values.put("occluded", occluded);

        publishTelemetry(values, occluded ? "OCCLUSION" : null, occluded ? 2 : null);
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



