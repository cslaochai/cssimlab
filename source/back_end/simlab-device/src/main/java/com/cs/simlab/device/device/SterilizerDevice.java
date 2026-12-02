package com.cs.simlab.device.device;

import com.cs.simlab.device.config.DevicePlatformProperties;
import com.fasterxml.jackson.databind.JsonNode;
import org.eclipse.paho.client.mqttv3.MqttException;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;

/**
 * 压力蒸汽/低温等离子/环氧乙烷灭菌器与内镜洗消机。
 * <p>
 * 按真实程序走状态机：IDLE → WARMUP → STERILIZE → DRY → IDLE。
 * 灭菌阶段温度与压力是放行依据，生物监测结果（BI）决定本批次器械能不能发。
 * 程序失败会中止回 IDLE；生物监测阳性按严重告警上报，必须停用该批次。
 */
public class SterilizerDevice extends DeviceRuntime {

    private static final String[] PHASES = {"IDLE", "WARMUP", "STERILIZE", "DRY"};

    private final String location;
    private final boolean lowTemp;

    private final double failProb;
    private final double biPositiveProb;

    private int phaseIndex;
    private int phaseTicks;
    private int cycleCount;
    private String biResult = "PENDING";
    private double temp;
    private double pressure;
    private boolean running;

    public SterilizerDevice(DevicePlatformProperties props, ScheduledExecutorService scheduler,
                            String id, String location, long intervalMs, boolean lowTemp) throws MqttException {
        super(props, scheduler, "sterilizer", id, intervalMs);
        this.location = location;
        this.lowTemp = lowTemp;
        this.failProb = probPerTick(0.6, true, props.getFaultScale());
        this.biPositiveProb = probPerTick(0.02, true, props.getFaultScale());
        this.phaseIndex = 0;
        this.phaseTicks = 0;
        this.temp = 28 + gaussian() * 2;
        this.pressure = 0;
        this.running = false;
        declarePower("mains", "插电");
    }

    @Override
    protected Map<String, Object> statusExtra() {
        Map<String, Object> m = new LinkedHashMap<>(super.statusExtra());
        m.put("location", location);
        m.put("program", lowTemp ? "低温等离子" : "高温蒸汽");
        return m;
    }

    @Override
    public String phase() {
        return PHASES[phaseIndex];
    }

    @Override
    protected void step() {
        long now = System.currentTimeMillis();
        int ticksPerPhase = 6;

        if (phaseIndex == 0) {
            // IDLE 待机：每 3~8 分钟来一批新器械
            if (chance(probPerTick(10, false, props.getEventScale()))) {
                phaseIndex = 1;
                phaseTicks = 0;
                running = true;
                cycleCount++;
                biResult = "PENDING";
                publishEvent("CYCLE_STARTED", "开始第 " + cycleCount + " 循环（" + PHASES[1] + "）", 1);
            }
        } else {
            phaseTicks++;
            if (phaseTicks >= ticksPerPhase) {
                phaseTicks = 0;
                if (chance(failProb) && phaseIndex == 2) {
                    phaseIndex = 0;
                    running = false;
                    publishEvent("STERILIZE_FAILED", "灭菌阶段温度/压力未达标，程序中止", 3);
                } else {
                    phaseIndex = (phaseIndex + 1) % PHASES.length;
                    if (phaseIndex == 0) {
                        running = false;
                        biResult = chance(biPositiveProb) ? "POSITIVE" : "NEGATIVE";
                        publishEvent("CYCLE_COMPLETE", "循环完成，生物监测 " + biResult, 1);
                        if ("POSITIVE".equals(biResult)) {
                            publishEvent("BI_POSITIVE", "生物监测阳性，本批次器械禁止放行", 3);
                        }
                    }
                }
            }
        }

        double targetTemp;
        double targetPressure;
        switch (PHASES[phaseIndex]) {
            case "WARMUP" -> {
                targetTemp = lowTemp ? 55 : 121;
                targetPressure = 0;
            }
            case "STERILIZE" -> {
                targetTemp = lowTemp ? 55 : 134;
                targetPressure = lowTemp ? 0 : 205;
            }
            case "DRY" -> {
                targetTemp = 80;
                targetPressure = -20;
            }
            default -> {
                targetTemp = 28;
                targetPressure = 0;
            }
        }
        temp += 0.25 * (targetTemp - temp) + gaussian() * 0.4;
        pressure += 0.3 * (targetPressure - pressure) + gaussian() * 1.5;

        boolean alarm = "POSITIVE".equals(biResult);
        updateState(running ? "RUNNING" : (alarm ? "ALARM" : "IDLE"));

        Map<String, Object> values = new LinkedHashMap<>();
        values.put("phase", PHASES[phaseIndex]);
        values.put("tempC", round1(temp));
        values.put("pressureKpa", round1(Math.max(-60, pressure)));
        values.put("cycleCount", cycleCount);
        values.put("biResult", biResult);
        values.put("running", running);
        publishTelemetry(values, alarm ? "BI_POSITIVE" : null, alarm ? 3 : null);
    }

    @Override
    protected void onCommand(JsonNode payload) {
        String requestId = payload.path("requestId").asText(null);
        String action = payload.path("action").asText("");
        if ("startCycle".equals(action)) {
            if (phaseIndex == 0) {
                phaseIndex = 1;
                phaseTicks = 0;
                running = true;
                cycleCount++;
                biResult = "PENDING";
                publishAck(requestId, true, "已启动手动循环");
            } else {
                publishAck(requestId, false, "设备正在运行，不能重复启动");
            }
            return;
        }
        publishAck(requestId, false, "不支持的指令：" + action);
    }
}
