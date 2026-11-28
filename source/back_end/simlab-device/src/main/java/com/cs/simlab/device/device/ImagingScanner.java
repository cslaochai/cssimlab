package com.cs.simlab.device.device;

import com.cs.simlab.device.config.DevicePlatformProperties;
import com.fasterxml.jackson.databind.JsonNode;
import org.eclipse.paho.client.mqttv3.MqttException;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;

/**
 * 医学影像扫描设备（CT / MRI / DR / 超声）。
 *
 * <p>共性流程：待机 → 预热 → 扫描中（进度 0→100）→ 图像重建/后处理 → 待机；
 * 各类设备的专属指标（管电压/管电流/层数、序列/通道、摄片数、探头/帧率）按类型装配。
 * 影像设备是市电驱动的大型固定装备，没有电池概念。
 */
public class ImagingScanner extends DeviceRuntime {

    private final String room;

    /** 阶段：IDLE 待机 / WARMING 预热 / SCANNING 扫描中 / PROCESSING 后处理 / ALARM 告警。 */
    private String phase = "IDLE";
    private int ticksInPhase;
    private int warmupTicks;
    private int scanTicks;
    private int processTicks;
    private double progress;
    private int studiesDone;
    private int imagesDone;
    private String examRef = "";

    // CT / DR 通用射线参数
    private double kvp;
    private double ma;
    private double mas;
    private int sliceCount;
    // MRI
    private String sequence = "T1WI";
    private int channels = 16;
    private double gradientTemp;
    // DR
    private int views;
    private int exposureMs;
    // 超声
    private String probe = "凸阵探头";
    private double depthMm;
    private double frameRate;

    private static final String[] MRI_SEQUENCES = {"T1WI", "T2WI", "DWI", "FLAIR", "T1WI增强"};
    private static final String[] US_PROBES = {"凸阵探头", "线阵探头", "腔内探头"};

    public ImagingScanner(DevicePlatformProperties props, ScheduledExecutorService scheduler,
                          String type, String id, String room, long intervalMs) throws MqttException {
        super(props, scheduler, type, id, intervalMs);
        this.room = room;
        declarePower("mains", "插电");
        this.warmupTicks = 2 + rnd.nextInt(3);
        this.scanTicks = 6 + rnd.nextInt(7);
        this.processTicks = 2 + rnd.nextInt(2);
        this.gradientTemp = 18 + gaussian() * 0.5;
        this.depthMm = 120 + gaussian() * 10;
        this.frameRate = 30 + gaussian() * 3;
        // 开局先预热，避免一上来全是待机
        enterPhase("WARMING");
    }

    @Override
    protected Map<String, Object> statusExtra() {
        Map<String, Object> m = new LinkedHashMap<>(super.statusExtra());
        m.put("room", room);
        m.put("studiesDone", studiesDone);
        return m;
    }

    private void enterPhase(String next) {
        phase = next;
        ticksInPhase = 0;
        switch (next) {
            case "WARMING" -> progress = 0;
            case "SCANNING" -> startStudy();
            case "PROCESSING" -> imagesDone++;
            default -> {
            }
        }
        updateState(phase);
    }

    private void startStudy() {
        examRef = "EX-" + seq.incrementAndGet();
        progress = 0;
        sliceCount = 0;
        views = 0;
        switch (type) {
            case "ct" -> {
                kvp = 120 + gaussian() * 5;
                ma = 180 + gaussian() * 30;
                sliceCount = 20 + rnd.nextInt(60);
            }
            case "mri" -> {
                sequence = MRI_SEQUENCES[rnd.nextInt(MRI_SEQUENCES.length)];
                channels = rnd.nextBoolean() ? 16 : 32;
                sliceCount = 15 + rnd.nextInt(40);
            }
            case "dr" -> {
                kvp = 70 + gaussian() * 8;
                mas = 20 + gaussian() * 6;
                views = 1 + rnd.nextInt(2);
                exposureMs = rnd.nextInt(8, 25);
            }
            case "ultrasound" -> {
                probe = US_PROBES[rnd.nextInt(US_PROBES.length)];
                depthMm = 120 + gaussian() * 10;
                frameRate = 30 + gaussian() * 3;
            }
            default -> {
            }
        }
    }

    @Override
    protected void step() {
        ticksInPhase++;
        switch (phase) {
            case "WARMING" -> {
                if (ticksInPhase >= warmupTicks) {
                    enterPhase("SCANNING");
                }
            }
            case "SCANNING" -> {
                progress = Math.min(100, progress + 100.0 / scanTicks);
                driftTypeMetrics();
                if (progress >= 100) {
                    publishEvent("STUDY_DONE", examRef + " 扫描完成，进入图像重建", 1);
                    enterPhase("PROCESSING");
                }
            }
            case "PROCESSING" -> {
                if (ticksInPhase >= processTicks) {
                    studiesDone++;
                    enterPhase("IDLE");
                }
            }
            default -> {
                // 待机：随机间隔后重新预热接下一位受检者
                if (chance(probPerTick(0.25, true, props.getFaultScale()))) {
                    enterPhase("WARMING");
                }
            }
        }

        // 偶发球管/梯度温偏高告警，下一阶段自动恢复，不长期挂死
        if ("ct".equals(type) && chance(probPerTick(0.05, true, props.getFaultScale()))) {
            publishEvent("TUBE_HOT", "球管温度偏高，暂停扫描散热", 2);
        }

        publishTelemetry(metricsForType(), null, null);
    }

    private void driftTypeMetrics() {
        if ("ct".equals(type)) {
            kvp += 0.1 * (120 - kvp) + gaussian() * 1.5;
            ma += 0.1 * (200 - ma) + gaussian() * 5;
            mas = kvp * ma / 1000.0;
        } else if ("mri".equals(type)) {
            gradientTemp += 0.1 * (18 - gradientTemp) + gaussian() * 0.2;
        } else if ("dr".equals(type)) {
            mas += 0.1 * (22 - mas) + gaussian() * 1;
        } else if ("ultrasound".equals(type)) {
            depthMm += 0.1 * (120 - depthMm) + gaussian() * 2;
            frameRate += 0.1 * (30 - frameRate) + gaussian() * 1;
        }
    }

    private Map<String, Object> metricsForType() {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("progressPct", (int) Math.round(progress));
        v.put("studiesDone", studiesDone);
        v.put("imagesDone", imagesDone);
        v.put("examRef", examRef);
        v.put("room", room);
        switch (type) {
            case "ct" -> {
                v.put("kvp", (int) Math.round(kvp));
                v.put("ma", (int) Math.round(ma));
                v.put("doseMas", round1(mas));
                v.put("sliceCount", sliceCount);
            }
            case "mri" -> {
                v.put("sequence", sequence);
                v.put("channels", channels);
                v.put("sliceCount", sliceCount);
                v.put("gradientTempC", round1(gradientTemp));
            }
            case "dr" -> {
                v.put("kvp", (int) Math.round(kvp));
                v.put("mas", round1(mas));
                v.put("views", views);
                v.put("exposureMs", exposureMs);
            }
            case "ultrasound" -> {
                v.put("probe", probe);
                v.put("depthMm", (int) Math.round(depthMm));
                v.put("frameRate", (int) Math.round(frameRate));
            }
            default -> {
            }
        }
        return v;
    }

    @Override
    protected void onCommand(JsonNode payload) {
        publishAck(payload.path("requestId").asText(null), false, "影像设备检查参数须由本机操作台设置");
    }
}
