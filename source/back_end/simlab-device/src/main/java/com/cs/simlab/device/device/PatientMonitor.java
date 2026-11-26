package com.cs.simlab.device.device;

import com.cs.simlab.device.config.DevicePlatformProperties;
import com.fasterxml.jackson.databind.JsonNode;
import org.eclipse.paho.client.mqttv3.MqttException;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;

/**
 * 床旁监护仪：心率、血氧饱和度、无创血压、呼吸率、体温。
 *
 * <p>这里造的是"患者的异常"，不是"报文的异常"：ICU 患者病情波动时，指标真的落进病理区间
 * （血压 180/105、血氧 86%、心率 140、体温 39℃），而报文结构始终完整、时间戳正常、字段齐全，
 * HIS 拿到的是可以入库的真实读数，需要的是规则判断与报警处置，不是报文校验。
 *
 * <p>报警节奏按临床习惯：先越界、持续一段时间、指标回落进正常区间才撤警（回差），
 * 不做"读数抖一下就报"的瞬时报警。
 */
public class PatientMonitor extends DeviceRuntime {

    /** 病理状态：一种异常对应一组目标读数。患者同一时刻只处于一种状态。 */
    private enum Condition {
        HYPERTENSION("血压显著升高", 2),
        HYPOTENSION("血压偏低，休克风险", 3),
        TACHYCARDIA("心动过速", 2),
        LOW_SPO2("低氧血症", 2),
        APNEA("呼吸暂停", 3),
        CARDIAC_ARREST("心脏停搏", 3),
        FEVER("体温升高", 2);

        private final String label;
        private final int level;

        Condition(String label, int level) {
            this.label = label;
            this.level = level;
        }

        public String label() {
            return label;
        }

        public int level() {
            return level;
        }
    }

    private final String bed;
    private final String ward;
    private final String patientNo;

    /** 每 tick 进入一次病理状态的概率，由"每小时几次"换算而来。 */
    private final double abnormalProb;

    /** 当前读数：一阶惯性逼近目标值，读数不会跳变。 */
    private double heartRate;
    private double spo2;
    private double sbp;
    private double dbp;
    private double respRate;
    private double tempC;

    /** 目标读数：平稳期等于基础值，异常期等于病理值。 */
    private double targetHr;
    private double targetSpo2;
    private double targetSbp;
    private double targetDbp;
    private double targetRr;
    private double targetTemp;

    private Condition condition;
    private long conditionUntil;

    /** 报警挂起：异常态结束后指标仍偏高，报警要一直挂着，回落到正常区间才撤。 */
    private boolean alarming;
    private String alarmCode;
    private int alarmLevel;

    public PatientMonitor(DevicePlatformProperties props, ScheduledExecutorService scheduler, String id,
                          String bed, String ward, String patientNo, long intervalMs) throws MqttException {
        super(props, scheduler, "monitor", id, intervalMs);
        this.bed = bed;
        this.ward = ward;
        this.patientNo = patientNo;
        this.abnormalProb = probPerTick(props.getMonitorVitalAbnormalPerHour(), false, props.getEventScale());

        // 每个患者的基础体征略有差异，不是一堆 72/97/120 的样板病人
        this.heartRate = 68 + rnd.nextDouble(0, 20);
        this.spo2 = 96 + rnd.nextDouble(0, 2);
        this.sbp = 108 + rnd.nextDouble(0, 26);
        this.dbp = 68 + rnd.nextDouble(0, 14);
        this.respRate = 15 + rnd.nextDouble(0, 3);
        this.tempC = 36.4 + rnd.nextDouble(0, 0.5);
        resetTargets();
    }

    @Override
    protected Map<String, Object> statusExtra() {
        Map<String, Object> m = new LinkedHashMap<>(super.statusExtra());
        m.put("bed", bed);
        m.put("ward", ward);
        m.put("patientNo", patientNo);
        m.put("capability", "readonly");
        return m;
    }

    @Override
    protected void step() {
        long now = System.currentTimeMillis();

        // 异常期结束：目标回到基础值，读数靠惯性慢慢回落，报警等回到正常区间再撤
        if (condition != null && now > conditionUntil) {
            condition = null;
            resetTargets();
        }
        // 平稳期才有机会发生下一次异常
        if (condition == null && chance(abnormalProb)) {
            startCondition(now);
        }

        // 心脏停搏是"读数真的归零"：没有电活动就没有心率，没有灌注就测不出血压和血氧。
        // 这类 0 是合法读数，不是坏报文，照常发 MQTT，由 HIS 侧按临床规则判危急值。
        if (condition == Condition.CARDIAC_ARREST) {
            heartRate = 0;
            spo2 = 0;
            sbp = 0;
            dbp = 0;
            respRate = 0;
            tempC += 0.2 * (targetTemp - tempC) + gaussian() * 0.05;
        } else {
            heartRate += 0.25 * (targetHr - heartRate) + gaussian() * 1.0;
            spo2 += 0.25 * (targetSpo2 - spo2) + gaussian() * 0.35;
            sbp += 0.2 * (targetSbp - sbp) + gaussian() * 1.5;
            dbp += 0.2 * (targetDbp - dbp) + gaussian() * 1.0;
            respRate += 0.2 * (targetRr - respRate) + gaussian() * 0.5;
            tempC += 0.2 * (targetTemp - tempC) + gaussian() * 0.05;
        }

        // 量程硬边界：噪声再大也不产生负数或超出传感器量程的读数
        heartRate = clamp(heartRate, 0, 260);
        spo2 = clamp(spo2, 0, 100);
        sbp = clamp(sbp, 0, 260);
        dbp = clamp(dbp, 0, 160);
        respRate = clamp(respRate, 0, 60);
        tempC = clamp(tempC, 20, 45);

        if (condition == null && alarming && backToNormal()) {
            alarming = false;
            publishEvent(alarmCode.equals("CARDIAC_ARREST") ? "ROSC" : "VITAL_RECOVER",
                    alarmCode.equals("CARDIAC_ARREST") ? "自主循环恢复（ROSC），转入复苏后监护" : "生命体征回到平稳区间，撤警", 1);
        }

        updateState(alarming ? "ALARM" : "RUNNING");

        Map<String, Object> values = new LinkedHashMap<>();
        values.put("heartRate", (int) Math.round(heartRate));
        values.put("spo2", (int) Math.round(spo2));
        values.put("sbp", (int) Math.round(sbp));
        values.put("dbp", (int) Math.round(dbp));
        values.put("respRate", (int) Math.round(respRate));
        values.put("tempC", round1(tempC));

        publishTelemetry(values, alarming ? alarmCode : null, alarming ? alarmLevel : null);
    }

    private void startCondition(long now) {
        Condition[] all = Condition.values();
        condition = all[rnd.nextInt(all.length)];
        conditionUntil = now + rnd.nextLong(3 * 60_000, 10 * 60_000);

        String detail;
        switch (condition) {
            case HYPERTENSION -> {
                targetHr = rnd.nextDouble(80, 100);
                targetSpo2 = rnd.nextDouble(94, 97);
                targetSbp = rnd.nextDouble(168, 195);
                targetDbp = rnd.nextDouble(98, 115);
                targetRr = rnd.nextDouble(17, 22);
                targetTemp = rnd.nextDouble(36.4, 37.2);
                detail = String.format("血压升至 %d/%d mmHg，超过 160/100 报警线",
                        (int) targetSbp, (int) targetDbp);
            }
            case HYPOTENSION -> {
                targetHr = rnd.nextDouble(105, 128);   // 低血压的代偿性心动过速
                targetSpo2 = rnd.nextDouble(93, 96);
                targetSbp = rnd.nextDouble(72, 88);
                targetDbp = rnd.nextDouble(42, 56);
                targetRr = rnd.nextDouble(20, 26);
                targetTemp = rnd.nextDouble(36.0, 36.6);
                detail = String.format("血压降至 %d/%d mmHg，低于 90/60，心率代偿性升高至 %d",
                        (int) targetSbp, (int) targetDbp, (int) targetHr);
            }
            case TACHYCARDIA -> {
                targetHr = rnd.nextDouble(128, 152);
                targetSpo2 = rnd.nextDouble(94, 97);
                targetSbp = rnd.nextDouble(120, 145);
                targetDbp = rnd.nextDouble(76, 92);
                targetRr = rnd.nextDouble(18, 24);
                targetTemp = rnd.nextDouble(36.5, 37.3);
                detail = String.format("心率升至 %d 次/分，持续超过 120", (int) targetHr);
            }
            case LOW_SPO2 -> {
                targetHr = rnd.nextDouble(105, 125);
                targetSpo2 = rnd.nextDouble(82, 89);
                targetSbp = rnd.nextDouble(105, 132);
                targetDbp = rnd.nextDouble(66, 82);
                targetRr = rnd.nextDouble(24, 30);     // 低氧时呼吸代偿性增快
                targetTemp = rnd.nextDouble(36.3, 37.2);
                detail = String.format("血氧饱和度降至 %d%%，呼吸增快至 %d 次/分",
                        (int) targetSpo2, (int) targetRr);
            }
            case APNEA -> {
                targetHr = rnd.nextDouble(58, 78);
                targetSpo2 = rnd.nextDouble(80, 88);
                targetSbp = rnd.nextDouble(95, 120);
                targetDbp = rnd.nextDouble(58, 76);
                targetRr = 0;                        // 无自主呼吸
                targetTemp = rnd.nextDouble(36.4, 37.2);
                conditionUntil = now + rnd.nextLong(60_000, 240_000);
                detail = String.format("呼吸率 0 次/分，血氧降至 %d%%，心率 %d 次/分",
                        (int) targetSpo2, (int) targetHr);
            }
            case CARDIAC_ARREST -> {
                // 心脏停搏：没有电活动就没有心率，没有灌注就测不出血压和血氧，读数就是 0
                targetHr = 0;
                targetSpo2 = 0;
                targetSbp = 0;
                targetDbp = 0;
                targetRr = 0;
                targetTemp = rnd.nextDouble(36.2, 37.0);
                conditionUntil = now + rnd.nextLong(45_000, 180_000);
                detail = "心率 0、血压 0/0、血氧 0，立即启动心肺复苏";
            }
            default -> {
                targetHr = rnd.nextDouble(98, 118);
                targetSpo2 = rnd.nextDouble(94, 97);
                targetSbp = rnd.nextDouble(112, 132);
                targetDbp = rnd.nextDouble(68, 84);
                targetRr = rnd.nextDouble(19, 24);
                targetTemp = rnd.nextDouble(38.5, 39.6);
                detail = String.format("体温升至 %.1f℃，超过 38.5℃ 发热报警线", targetTemp);
            }
        }

        alarming = true;
        alarmCode = condition.name();
        alarmLevel = condition.level();
        publishEvent(condition.name(), condition.label() + "：" + detail, condition.level());
    }

    /** 撤警条件：所有指标都回到可接受区间，避免在报警线上来回跳。 */
    private boolean backToNormal() {
        return heartRate >= 50 && heartRate <= 120
                && spo2 >= 93
                && sbp >= 90 && sbp <= 160
                && dbp >= 55 && dbp <= 100
                && respRate >= 10 && respRate <= 26
                && tempC >= 36.0 && tempC <= 37.5;
    }

    private static double clamp(double v, double min, double max) {
        return Math.max(min, Math.min(max, v));
    }

    private void resetTargets() {        targetHr = 74;
        targetSpo2 = 97;
        targetSbp = 120;
        targetDbp = 76;
        targetRr = 16;
        targetTemp = 36.7;
    }

    @Override
    protected void onCommand(JsonNode payload) {
        publishAck(payload.path("requestId").asText(null), false, "监护仪为只读设备，参数需在面板上设置");
    }
}
