package com.cs.simlab.device.device;

import com.cs.simlab.device.config.DevicePlatformProperties;
import com.cs.simlab.device.device.VitalWaveformSim.Rhythm;
import com.cs.simlab.device.device.VitalWaveformSim.RespPattern;
import com.fasterxml.jackson.databind.JsonNode;
import org.eclipse.paho.client.mqttv3.MqttException;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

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
        HYPERTENSION("血压升高", 2, Rhythm.SINUS, RespPattern.NORMAL),
        HYPOTENSION("血压偏低，休克风险", 3, Rhythm.SINUS, RespPattern.NORMAL),
        TACHYCARDIA("窦性心动过速", 2, Rhythm.SINUS, RespPattern.NORMAL),
        LOW_SPO2("低氧血症", 2, Rhythm.SINUS, RespPattern.NORMAL),
        APNEA("呼吸暂停", 3, Rhythm.SINUS, RespPattern.APNEA),
        CARDIAC_ARREST("心脏停搏", 3, Rhythm.ASYSTOLE, RespPattern.APNEA),
        FEVER("体温升高", 2, Rhythm.SINUS, RespPattern.NORMAL),
        AFIB("心房颤动", 2, Rhythm.AFIB, RespPattern.NORMAL),
        BRADYCARDIA("窦性心动过缓", 2, Rhythm.BRADYCARDIA, RespPattern.NORMAL),
        PVC("室性早搏", 2, Rhythm.PVC, RespPattern.NORMAL),
        TACHYPNEA("呼吸急促", 1, Rhythm.SINUS, RespPattern.TACHYPNEA),
        VFIB("心室颤动", 3, Rhythm.VFIB, RespPattern.APNEA);

        private final String label;
        private final int level;
        private final Rhythm rhythm;
        private final RespPattern respPattern;

        Condition(String label, int level, Rhythm rhythm, RespPattern respPattern) {
            this.label = label;
            this.level = level;
            this.rhythm = rhythm;
            this.respPattern = respPattern;
        }

        public String label() {
            return label;
        }

        public int level() {
            return level;
        }

        public Rhythm rhythm() {
            return rhythm;
        }

        public RespPattern respPattern() {
            return respPattern;
        }
    }

    private final String bed;
    private final String ward;
    private final String patientNo;
    /** 台账床号（与 location 分开存：bed 里可能是"消化内科一病区 14床"整串位置）。 */
    private final String bedNo;
    /** 空床门禁：床上没有在院患者时监护仪停机，不产生任何患者体征/波形。 */
    private final BedOccupancyProvider occupancy;
    private volatile boolean standby;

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

    /** 当前心律 / 呼吸模式：驱动波形形态，也随数值遥测上报判读标签。 */
    private Rhythm rhythm = Rhythm.SINUS;
    private RespPattern respPattern = RespPattern.NORMAL;

    /** 波形仿真器：ECG / RESP / PLETH 连续曲线，独立于 5 秒一次的数值遥测。 */
    private final VitalWaveformSim wave;
    private final boolean waveEnabled;
    private final long waveIntervalMs;

    /** 报警挂起：异常态结束后指标仍偏高，报警要一直挂着，回落到正常区间才撤。 */
    private boolean alarming;
    private String alarmCode;
    private int alarmLevel;

    public PatientMonitor(DevicePlatformProperties props, ScheduledExecutorService scheduler, String id,
                          String bed, String ward, String patientNo, long intervalMs) throws MqttException {
        this(props, scheduler, id, bed, ward, patientNo, intervalMs, null, null);
    }

    public PatientMonitor(DevicePlatformProperties props, ScheduledExecutorService scheduler, String id,
                          String bed, String ward, String patientNo, long intervalMs,
                          String bedNo, BedOccupancyProvider occupancy) throws MqttException {
        super(props, scheduler, "monitor", id, intervalMs);
        this.bed = bed;
        this.ward = ward;
        this.patientNo = patientNo;
        this.bedNo = bedNo;
        this.occupancy = occupancy;
        this.abnormalProb = probPerTick(props.getMonitorVitalAbnormalPerHour(), false, props.getEventScale());
        this.waveEnabled = props.isMonitorWaveEnabled();
        this.waveIntervalMs = props.getMonitorWaveIntervalMs();
        this.wave = new VitalWaveformSim(props.getSeed(), id);

        // 每个患者的基础体征略有差异，不是一堆 72/97/120 的样板病人
        this.heartRate = 68 + rnd.nextDouble(0, 20);
        this.spo2 = 96 + rnd.nextDouble(0, 2);
        this.sbp = 108 + rnd.nextDouble(0, 26);
        this.dbp = 68 + rnd.nextDouble(0, 14);
        this.respRate = 15 + rnd.nextDouble(0, 3);
        this.tempC = 36.4 + rnd.nextDouble(0, 0.5);
        resetTargets();

        // 波形走独立高频任务：数值遥测仍是 5 秒一拍，曲线按 waveIntervalMs 成批推 /wave 主题。
        // 设备未连上时 publish 内部静默跳过，不会把任务搞挂。
        if (waveEnabled) {
            scheduler.scheduleAtFixedRate(this::emitWave, 800, waveIntervalMs, TimeUnit.MILLISECONDS);
        }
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

        // ADT 门禁：床上没有在院患者，监护仪停机（IDLE），不发数值也不发波形。
        // 不能发 0/0/0——那会被 HIS 判成心脏停搏/血氧为零，反而是更严重的假告警。
        Boolean occupied = occupancy == null ? null : occupancy.hasPatient(bed, bedNo);
        if (Boolean.FALSE.equals(occupied) || (occupied == null && standby)) {
            enterStandby();
            return;
        }
        if (standby) {
            leaveStandby();
        }

        // 异常期结束：目标回到基础值，读数靠惯性慢慢回落，报警等回到正常区间再撤
        if (condition != null && now > conditionUntil) {
            condition = null;
            resetTargets();
            rhythm = Rhythm.SINUS;
            respPattern = RespPattern.NORMAL;
        }
        // 平稳期才有机会发生下一次异常
        if (condition == null && chance(abnormalProb)) {
            startCondition(now);
        }

        // 心脏停搏 / 室颤是"读数真的归零"：没有有效搏出就没有心率，没有灌注就测不出血压和血氧。
        // 这类 0 是合法读数，不是坏报文，照常发 MQTT，由 HIS 侧按临床规则判危急值。
        // 区别在波形：停搏是直线，室颤是杂乱颤动小波（由波形仿真器按心律模式出形）。
        if (condition == Condition.CARDIAC_ARREST || condition == Condition.VFIB) {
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

        // 把当前读数与心律/呼吸模式交给波形仿真器；波形任务按自己的高频节奏取点。
        wave.setVitals(heartRate, respRate, spo2, rhythm, respPattern);

        Map<String, Object> values = new LinkedHashMap<>();
        values.put("heartRate", (int) Math.round(heartRate));
        values.put("spo2", (int) Math.round(spo2));
        values.put("sbp", (int) Math.round(sbp));
        values.put("dbp", (int) Math.round(dbp));
        values.put("respRate", (int) Math.round(respRate));
        values.put("tempC", round1(tempC));
        values.put("rhythm", rhythm.name());
        values.put("rhythmLabel", rhythm.label());
        values.put("respPattern", respPattern.name());

        publishTelemetry(values, alarming ? alarmCode : null, alarming ? alarmLevel : null);
    }

    /** 空床停机：状态转 IDLE，清掉在途病理状态与报警，不再推任何读数/波形。 */
    private void enterStandby() {
        if (!standby) {
            standby = true;
            condition = null;
            alarming = false;
            alarmCode = null;
            alarmLevel = 0;
            updateState("IDLE");
            log.info("{} 床位 {} 无在院患者，监护仪转入待机（不采集体征/波形）", id, bed);
        }
    }

    /** 床位重新分配患者：从基础体征重新开始，不继承上一位患者的病理状态。 */
    private void leaveStandby() {
        standby = false;
        condition = null;
        alarming = false;
        alarmCode = null;
        alarmLevel = 0;
        heartRate = 68 + rnd.nextDouble(0, 20);
        spo2 = 96 + rnd.nextDouble(0, 2);
        sbp = 108 + rnd.nextDouble(0, 26);
        dbp = 68 + rnd.nextDouble(0, 14);
        respRate = 15 + rnd.nextDouble(0, 3);
        tempC = 36.4 + rnd.nextDouble(0, 0.5);
        rhythm = Rhythm.SINUS;
        respPattern = RespPattern.NORMAL;
        resetTargets();
        log.info("{} 床位 {} 已分配在院患者，监护仪恢复采集", id, bed);
    }

    private void startCondition(long now) {
        Condition[] all = Condition.values();
        condition = all[rnd.nextInt(all.length)];
        conditionUntil = now + rnd.nextLong(3 * 60_000, 10 * 60_000);

        rhythm = condition.rhythm();
        respPattern = condition.respPattern();

        String detail = "";
        switch (condition) {
            case HYPERTENSION -> {
                targetHr = rnd.nextDouble(80, 100);
                targetSpo2 = rnd.nextDouble(94, 97);
                targetRr = rnd.nextDouble(17, 22);
                targetTemp = rnd.nextDouble(36.4, 37.2);
                // 高血压分级：约一半是 1 级（140~159/90~99），一半是 2~3 级（≥160/100）
                if (chance(0.5)) {
                    targetSbp = rnd.nextDouble(145, 159);
                    targetDbp = rnd.nextDouble(92, 99);
                    detail = String.format("1 级高血压 %d/%d mmHg", (int) targetSbp, (int) targetDbp);
                } else {
                    targetSbp = rnd.nextDouble(168, 195);
                    targetDbp = rnd.nextDouble(98, 115);
                    detail = String.format("2~3 级高血压 %d/%d mmHg，超过 160/100 报警线",
                            (int) targetSbp, (int) targetDbp);
                }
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
                detail = String.format("窦性心动过速，心率 %d 次/分，持续超过 120", (int) targetHr);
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
                detail = "心率 0、血压 0/0、血氧 0，心电图呈直线，立即启动心肺复苏";
            }
            case AFIB -> {
                // 房颤：心室率偏快且绝对不齐，P 波消失；数值是平均心率，不齐由波形体现
                targetHr = rnd.nextDouble(100, 130);
                targetSpo2 = rnd.nextDouble(92, 96);
                targetSbp = rnd.nextDouble(110, 135);
                targetDbp = rnd.nextDouble(68, 86);
                targetRr = rnd.nextDouble(16, 22);
                targetTemp = rnd.nextDouble(36.5, 37.2);
                detail = String.format("心房颤动，心室率平均 %d 次/分，节律绝对不齐", (int) targetHr);
            }
            case BRADYCARDIA -> {
                targetHr = rnd.nextDouble(38, 55);
                targetSpo2 = rnd.nextDouble(94, 97);
                targetSbp = rnd.nextDouble(95, 120);
                targetDbp = rnd.nextDouble(60, 76);
                targetRr = rnd.nextDouble(12, 16);
                targetTemp = rnd.nextDouble(36.4, 37.0);
                detail = String.format("窦性心动过缓，心率 %d 次/分，低于 60", (int) targetHr);
            }
            case PVC -> {
                // 室性早搏：基础心率正常，波形每隔几拍出现一次宽大畸形 QRS + 代偿间歇
                targetHr = rnd.nextDouble(60, 80);
                targetSpo2 = rnd.nextDouble(95, 98);
                targetSbp = rnd.nextDouble(110, 130);
                targetDbp = rnd.nextDouble(68, 84);
                targetRr = rnd.nextDouble(15, 18);
                targetTemp = rnd.nextDouble(36.4, 37.2);
                detail = String.format("室性早搏，基础心率 %d 次/分，可见宽大畸形 QRS 波", (int) targetHr);
            }
            case TACHYPNEA -> {
                targetHr = rnd.nextDouble(88, 104);
                targetSpo2 = rnd.nextDouble(93, 96);
                targetSbp = rnd.nextDouble(110, 135);
                targetDbp = rnd.nextDouble(70, 88);
                targetRr = rnd.nextDouble(30, 38);   // 呼吸急促：浅而快
                targetTemp = rnd.nextDouble(36.5, 37.3);
                detail = String.format("呼吸急促，呼吸率 %d 次/分，超过 28", (int) targetRr);
            }
            case VFIB -> {
                // 室颤：无 QRS、无有效脉搏，血压血氧测不出；波形是杂乱颤动小波（非直线）
                targetHr = 0;
                targetSpo2 = 0;
                targetSbp = 0;
                targetDbp = 0;
                targetRr = rnd.nextDouble(0, 6);
                targetTemp = rnd.nextDouble(36.2, 37.0);
                conditionUntil = now + rnd.nextLong(30_000, 120_000);
                detail = "心室颤动：心电图杂乱无 QRS 波、无有效脉搏，立即除颤";
            }
            case FEVER -> {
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

    /** 波形批次：把本批 ECG/RESP/PLETH 采样推到独立 /wave 主题；数值遥测仍走 5 秒一拍。 */
    private void emitWave() {
        if (standby || !client.isConnected()) {
            return;
        }
        Map<String, Object> channels = wave.emit(waveIntervalMs);
        Map<String, Object> env = new LinkedHashMap<>();
        env.put("ts", now());
        env.put("deviceId", id);
        env.put("deviceType", type);
        env.put("hr", (int) Math.round(heartRate));
        env.put("rr", (int) Math.round(respRate));
        env.put("rhythm", rhythm.name());
        env.put("channels", channels);
        publish(baseTopic + "/wave", env, 0, false);
    }

    @Override
    public Map<String, Object> snapshot() {
        Map<String, Object> m = new LinkedHashMap<>(super.snapshot());
        m.put("bed", bed);
        m.put("ward", ward);
        m.put("patientNo", patientNo);
        m.put("rhythm", rhythm.name());
        m.put("rhythmLabel", rhythm.label());
        m.put("respPattern", respPattern.name());
        if (waveEnabled) {
            m.put("wave", wave.snapshot());
        }
        return m;
    }

    @Override
    protected void onCommand(JsonNode payload) {
        publishAck(payload.path("requestId").asText(null), false, "监护仪为只读设备，参数需在面板上设置");
    }
}
