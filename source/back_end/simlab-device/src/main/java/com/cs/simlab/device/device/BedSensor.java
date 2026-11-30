package com.cs.simlab.device.device;

import com.cs.simlab.device.config.DevicePlatformProperties;
import com.fasterxml.jackson.databind.JsonNode;
import org.eclipse.paho.client.mqttv3.MqttException;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;

/**
 * 智能床垫/离床监测：在床状态、心率、呼吸率、体动、翻身次数。
 * 老人/术后患者离床时间过长、心率异常要报；跌倒是极小概率的高危事件。
 */
public class BedSensor extends DeviceRuntime {

    private final String bed;
    private final String ward;
    /** 空床门禁：床垫只在"该病区该床有在院患者"时采集患者体征；null=未接 ADT，保持原行为。 */
    private final BedOccupancyProvider occupancy;
    private boolean emptyStandby;

    /** 每 tick 进入一次体征波动状态的概率，由"每床每小时几次"换算而来。 */
    private final double abnormalProb;

    private boolean inBed = true;
    private double heartRate = 72;
    private double respRate = 16;
    /** 体征目标值：平稳期是基础值，波动态是病理值；读数靠惯性逼近，不会跳变。 */
    private double targetHr = 72;
    private double targetResp = 16;
    private long abnormalUntil;
    private int turns;
    private long outSince;
    private boolean bedExitNotified;
    private boolean vitalAlarm;

    public BedSensor(DevicePlatformProperties props, ScheduledExecutorService scheduler, String id,
                     String bed, String ward, long intervalMs) throws MqttException {
        this(props, scheduler, id, bed, ward, intervalMs, null);
    }

    public BedSensor(DevicePlatformProperties props, ScheduledExecutorService scheduler, String id,
                     String bed, String ward, long intervalMs, BedOccupancyProvider occupancy) throws MqttException {
        super(props, scheduler, "bed", id, intervalMs);
        this.bed = bed;
        this.ward = ward;
        this.occupancy = occupancy;
        this.abnormalProb = probPerTick(props.getBedVitalAbnormalPerHour(), false, props.getEventScale());
        this.heartRate = 70 + gaussian() * 6;
        this.respRate = 16 + gaussian() * 1.5;
        this.targetHr = heartRate;
        this.targetResp = respRate;
    }

    @Override
    protected Map<String, Object> statusExtra() {
        Map<String, Object> m = new LinkedHashMap<>(super.statusExtra());
        m.put("bed", bed);
        m.put("ward", ward);
        return m;
    }

    @Override
    protected void step() {
        long now = System.currentTimeMillis();

        // ADT 门禁：床上没有在院患者，床垫只报"空床待机"，不造任何患者体征。
        // 未知（null）保持当前状态，避免 HIS 一次接口抖动把整层病区误打成待机。
        Boolean occupied = occupancy == null ? null : occupancy.hasPatient(ward, bed);
        if (Boolean.FALSE.equals(occupied) || (occupied == null && emptyStandby)) {
            stepEmptyBed();
            return;
        }
        if (emptyStandby) {
            resumeFromStandby();
        }

        // 患者上下床：真实病房一天几次（起夜/如厕/检查）；演示 0.5 次/小时/床
        if (chance(probPerTick(0.5, false, props.getEventScale()))) {
            inBed = !inBed;
            if (!inBed) {
                outSince = now;
                publishEvent("BED_EXIT", "患者离床", 1);
            } else {
                publishEvent("BED_RETURN", "患者返回床上", 1);
                bedExitNotified = false;
            }
        }

        // 体动与翻身：卧床患者约 1~2 小时翻身一次，不是每 5 秒翻一次
        if (inBed && chance(probPerTick(0.6, false, props.getEventScale()))) {
            turns++;
        }
        // 患者体征波动：术后/病情变化会出现一段心动过速、呼吸增快，持续几分钟后回稳。
        // 床垫只负责把读数据实上报，"异常"由阈值规则（VITAL_ABNORMAL）判定，报文本身始终完整。
        if (abnormalUntil == 0 && chance(abnormalProb)) {
            abnormalUntil = now + rnd.nextLong(2 * 60_000, 6 * 60_000);
            targetHr = rnd.nextDouble(122, 148);
            targetResp = rnd.nextDouble(26, 34);
        } else if (abnormalUntil != 0 && now > abnormalUntil) {
            abnormalUntil = 0;
            targetHr = 72;
            targetResp = 16;
        }
        heartRate += 0.2 * (targetHr - heartRate) + gaussian() * 1.2;
        respRate += 0.2 * (targetResp - respRate) + gaussian() * 0.4;

        boolean outTooLong = !inBed && now - outSince > 120_000;
        boolean vitalBad = inBed && (heartRate > 110 || heartRate < 50 || respRate > 26 || respRate < 8);
        if (vitalBad && !vitalAlarm) {
            vitalAlarm = true;
            publishEvent("VITAL_ABNORMAL", String.format("心率 %.0f / 呼吸 %.0f 超范围", heartRate, respRate), 2);
        } else if (!vitalBad && vitalAlarm) {
            vitalAlarm = false;
            publishEvent("VITAL_RECOVER", "生命体征恢复", 1);
        }
        if (outTooLong && !bedExitNotified) {
            bedExitNotified = true;
            publishEvent("BED_EXIT_LONG", "离床超过 2 分钟", 2);
        }

        updateState(vitalAlarm || outTooLong ? "ALARM" : "RUNNING");

        Map<String, Object> values = new LinkedHashMap<>();
        values.put("inBed", inBed);
        // 离床后床垫测不到体征，心率/呼吸回 0，页面显示"—"而不是把最后读数当仍在监测
        values.put("heartRate", inBed ? (int) Math.round(heartRate) : 0);
        values.put("respRate", inBed ? (int) Math.round(respRate) : 0);
        values.put("turns", turns);
        values.put("bodyMovement", inBed ? round2(Math.abs(gaussian()) * 0.5) : 0.0);

        String code = vitalAlarm ? "VITAL_ABNORMAL" : (outTooLong ? "BED_EXIT_LONG" : null);
        publishTelemetry(values, code, code == null ? null : 2);
    }

    /**
     * 空床待机：设备仍在线（HIS 能看出来床垫没坏），但读数里没有任何"患者体征"。
     * 不报离床/体征异常事件——床上本来就没人，离床和心率异常都无从谈起。
     */
    private void stepEmptyBed() {
        if (!emptyStandby) {
            emptyStandby = true;
            inBed = false;
            outSince = 0;
            bedExitNotified = true;
            vitalAlarm = false;
            abnormalUntil = 0;
            turns = 0;
            targetHr = 72;
            targetResp = 16;
            log.info("{} 床位 {}（{}）无在院患者，床垫转为空床待机", id, bed, ward);
        }
        updateState("IDLE");

        Map<String, Object> values = new LinkedHashMap<>();
        values.put("inBed", false);
        values.put("heartRate", 0);
        values.put("respRate", 0);
        values.put("turns", 0);
        values.put("bodyMovement", 0.0);
        publishTelemetry(values, null, null);
    }

    /** 床位分配了在院患者：床垫从待机恢复采集，翻身/离床状态全部从零开始。 */
    private void resumeFromStandby() {
        emptyStandby = false;
        inBed = true;
        outSince = 0;
        bedExitNotified = false;
        vitalAlarm = false;
        abnormalUntil = 0;
        turns = 0;
        heartRate = 70 + gaussian() * 6;
        respRate = 16 + gaussian() * 1.5;
        targetHr = heartRate;
        targetResp = respRate;
        log.info("{} 床位 {}（{}）已分配在院患者，床垫恢复采集", id, bed, ward);
    }

    @Override
    protected void onCommand(JsonNode payload) {
        publishAck(payload.path("requestId").asText(null), false, "床垫传感器不支持远程控制");
    }
}
