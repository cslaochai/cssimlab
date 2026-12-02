package com.cs.simlab.device.device;

import com.cs.simlab.device.config.DevicePlatformProperties;
import com.fasterxml.jackson.databind.JsonNode;
import org.eclipse.paho.client.mqttv3.MqttException;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;

/**
 * 医用纯水系统（透析用水 / 供应室 / 检验）。
 * <p>
 * 纯水不是"有没有水"的问题，而是水质漂移：树脂失效会让电导率爬升、余氯超标会腐蚀管路，
 * 产水量下降则拖慢透析排班。三个指标各自独立告警，恢复后上报恢复事件。
 */
public class WaterSystemDevice extends DeviceRuntime {

    private final String location;

    private final double conductivityProb;
    private final double chlorineProb;
    private final double flowProb;

    private double conductivity;
    private double flow;
    private double chlorine;
    private int tankPct;
    private long conductivityUntil;
    private long chlorineUntil;
    private long flowUntil;
    private boolean conductivityAlarm;
    private boolean chlorineAlarm;
    private boolean flowAlarm;

    public WaterSystemDevice(DevicePlatformProperties props, ScheduledExecutorService scheduler,
                             String id, String location, long intervalMs) throws MqttException {
        super(props, scheduler, "water", id, intervalMs);
        this.location = location;
        this.conductivityProb = probPerTick(0.5, true, props.getFaultScale());
        this.chlorineProb = probPerTick(0.4, true, props.getFaultScale());
        this.flowProb = probPerTick(0.3, true, props.getFaultScale());
        this.conductivity = 2.2 + gaussian() * 0.4;
        this.flow = 2.2 + gaussian() * 0.2;
        this.chlorine = 0.08 + gaussian() * 0.02;
        this.tankPct = 65 + rnd.nextInt(25);
        declarePower("mains", "插电");
    }

    @Override
    protected Map<String, Object> statusExtra() {
        Map<String, Object> m = new LinkedHashMap<>(super.statusExtra());
        m.put("location", location);
        m.put("standard", "电导率≤10μS/cm，余氯≤0.1mg/L");
        return m;
    }

    @Override
    protected void step() {
        long now = System.currentTimeMillis();

        if (conductivityUntil < now && chance(conductivityProb)) {
            conductivityUntil = now + rnd.nextLong(300_000, 900_000);
            publishEvent("CONDUCTIVITY_HIGH", "树脂失效，电导率上升", 2);
        }
        if (chlorineUntil < now && chance(chlorineProb)) {
            chlorineUntil = now + rnd.nextLong(180_000, 600_000);
            publishEvent("CHLORINE_HIGH", "余氯超标，活性炭罐需再生", 2);
        }
        if (flowUntil < now && chance(flowProb)) {
            flowUntil = now + rnd.nextLong(240_000, 720_000);
            publishEvent("WATER_FLOW_LOW", "水泵出力下降，产水量不足", 2);
        }

        double targetCond = conductivityUntil > now ? 11 + rnd.nextDouble(4) : 2.2;
        double targetFlow = flowUntil > now ? 1.0 + rnd.nextDouble(0.3) : 2.2;
        double targetChlorine = chlorineUntil > now ? 0.15 + rnd.nextDouble(0.1) : 0.08;
        conductivity += 0.15 * (targetCond - conductivity) + gaussian() * 0.08;
        flow += 0.15 * (targetFlow - flow) + gaussian() * 0.04;
        chlorine += 0.15 * (targetChlorine - chlorine) + gaussian() * 0.005;
        tankPct = Math.max(40, Math.min(95, tankPct + (int) Math.round(gaussian() * 2)));

        boolean condBad = conductivity > 10;
        boolean chlorineBad = chlorine > 0.1;
        boolean flowBad = flow < 1.2;
        if (condBad && !conductivityAlarm) {
            conductivityAlarm = true;
            publishEvent("CONDUCTIVITY_HIGH", String.format("电导率 %.1fμS/cm 超过 10 上限", conductivity), 2);
        }
        if (chlorineBad && !chlorineAlarm) {
            chlorineAlarm = true;
            publishEvent("CHLORINE_HIGH", String.format("余氯 %.2fmg/L 超过 0.1 上限", chlorine), 2);
        }
        if (flowBad && !flowAlarm) {
            flowAlarm = true;
            publishEvent("WATER_FLOW_LOW", String.format("产水量 %.1fL/min 低于 1.2", flow), 2);
        }
        if (!condBad) conductivityAlarm = false;
        if (!chlorineBad) chlorineAlarm = false;
        if (!flowBad) flowAlarm = false;

        updateState((condBad || chlorineBad || flowBad) ? "ALARM" : "RUNNING");

        Map<String, Object> values = new LinkedHashMap<>();
        values.put("conductivityUsCm", round2(Math.max(0.5, conductivity)));
        values.put("flowLpm", round2(Math.max(0, flow)));
        values.put("chlorineMgl", round2(Math.max(0, chlorine)));
        values.put("tankPct", tankPct);
        values.put("pumpOn", true);
        String alarm = condBad ? "CONDUCTIVITY_HIGH" : chlorineBad ? "CHLORINE_HIGH" : flowBad ? "WATER_FLOW_LOW" : null;
        publishTelemetry(values, alarm, alarm == null ? null : 2);
    }

    @Override
    protected void onCommand(JsonNode payload) {
        String requestId = payload.path("requestId").asText(null);
        publishAck(requestId, false, "纯水系统不接受远程控制");
    }
}
