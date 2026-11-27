package com.cs.simlab.device.device;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * 床旁监护波形仿真：II 导联 ECG、胸阻抗呼吸（RESP）、血氧脉搏波（PLETH）。
 *
 * <p>对标迈瑞/飞利浦多参数监护仪的通道口径：ECG 高频采样，呼吸与脉搏波低一档。
 * 仿真不必上真机的 250~500Hz，取 ECG 100Hz、其余 20Hz，看板滚动拼接后形态已经可辨。
 *
 * <p>波形由当前读数与心律/呼吸模式驱动：心率决定心动周期长度，心律模式决定 PQRST 形态
 * 与 R-R 整齐度，呼吸率决定呼吸波频率，血氧决定脉搏波幅度与饱满度。数值表（telemetry）
 * 与波形分开上报：数值是可入库的读数，波形是连续曲线，HIS 侧按各自通道订阅。
 *
 * <p>心律模型：
 * <ul>
 *   <li>SINUS / BRADYCARDIA：规整 P-QRS-T，周期 = 60/HR；</li>
 *   <li>AFIB 房颤：P 波消失、基线 f 波，逐拍 R-R 间期随机伸缩（绝对不齐）；</li>
 *   <li>PVC 室性早搏：基础窦性，每隔几拍插入一次宽大畸形 QRS，其后完全代偿间歇；</li>
 *   <li>VFIB 室颤：无 QRS、无周期，杂乱颤动小波；</li>
 *   <li>ASYSTOLE 停搏：平直基线。</li>
 * </ul>
 */
public class VitalWaveformSim {

    /** 心律判读码，与 telemetry metrics.rhythm 对齐。 */
    public enum Rhythm {
        SINUS("窦性心律"), AFIB("心房颤动"), PVC("室性早搏"),
        BRADYCARDIA("窦性心动过缓"), VFIB("心室颤动"), ASYSTOLE("心脏停搏");

        private final String label;

        Rhythm(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    /** 呼吸模式，与 telemetry metrics.respPattern 对齐。 */
    public enum RespPattern {
        NORMAL("正常呼吸"), TACHYPNEA("呼吸急促"), APNEA("呼吸暂停");

        private final String label;

        RespPattern(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    private static final int ECG_HZ = 100;
    private static final int WAVE_HZ = 20;
    private static final int ECG_WINDOW_SEC = 4;
    private static final int RESP_WINDOW_SEC = 8;

    private final Random rnd;

    /** 当前驱动读数：由监护仪每个采样周期写入。 */
    private volatile double hr = 72;
    private volatile double rr = 16;
    private volatile double spo2 = 97;
    private volatile Rhythm rhythm = Rhythm.SINUS;
    private volatile RespPattern respPattern = RespPattern.NORMAL;

    // ── 相位与时基 ──────────────────────────────────────────────────────
    private double ecgPhase;
    private double respPhase;
    private double tSec;
    private int beatCount;
    private boolean pvcThisBeat;
    private int pvcEvery = 4;
    /** 本拍长度（秒）：房颤逐拍不齐、早搏后代偿间歇都改它。 */
    private double currentBeatSec;

    // ── 环形缓冲：给 REST 快照/看板回放最近一段窗 ─────────────────────────
    private final double[] ecgBuf = new double[ECG_HZ * ECG_WINDOW_SEC];
    private final double[] plethBuf = new double[ECG_HZ * ECG_WINDOW_SEC];
    private final double[] respBuf = new double[WAVE_HZ * RESP_WINDOW_SEC];
    private int ecgIdx;
    private int plethIdx;
    private int respIdx;
    private int ecgCount;
    private int plethCount;
    private int respCount;

    public VitalWaveformSim(long seed, String deviceId) {
        this.rnd = new Random(seed == 0 ? System.nanoTime() : seed + 17L * deviceId.hashCode());
        this.currentBeatSec = 60.0 / 72.0;
    }

    /** 监护仪每个数值采样周期刷新一次驱动读数；波形任务按自己的节奏取。 */
    public void setVitals(double heartRate, double respRate, double spo2,
                          Rhythm rhythm, RespPattern respPattern) {
        this.hr = Math.max(0, heartRate);
        this.rr = Math.max(0, respRate);
        this.spo2 = Math.max(0, Math.min(100, spo2));
        this.rhythm = rhythm;
        this.respPattern = respPattern;
        if (rhythm == Rhythm.PVC) {
            pvcEvery = 3 + rnd.nextInt(3); // 每 3~5 拍一次早搏
            beatCount = 0;
            pvcThisBeat = false;
        }
    }

    /**
     * 推进一个批次（batchMs 内的波形），把点写进环形缓冲，并返回本批三通道采样。
     * 返回结构：{ecg:[..], pleth:[..], resp:[..]}，点序按时间从前到后。
     */
    public Map<String, Object> emit(long batchMs) {
        double dt = batchMs / 1000.0;
        List<Double> ecgOut = new ArrayList<>();
        List<Double> plethOut = new ArrayList<>();
        List<Double> respOut = new ArrayList<>();

        double ecgStep = 1.0 / ECG_HZ;
        int nEcg = Math.max(1, (int) Math.round(dt * ECG_HZ));
        for (int i = 0; i < nEcg; i++) {
            double[] ep = sampleEcg(ecgStep);
            ecgOut.add(round3(ep[0]));
            plethOut.add(round3(ep[1]));
            push(ecgBuf, ecgIdx, ep[0]);
            ecgIdx = (ecgIdx + 1) % ecgBuf.length;
            ecgCount++;
            push(plethBuf, plethIdx, ep[1]);
            plethIdx = (plethIdx + 1) % plethBuf.length;
            plethCount++;
        }

        double respStep = 1.0 / WAVE_HZ;
        int nResp = Math.max(1, (int) Math.round(dt * WAVE_HZ));
        for (int i = 0; i < nResp; i++) {
            double v = sampleResp(respStep);
            respOut.add(round3(v));
            push(respBuf, respIdx, v);
            respIdx = (respIdx + 1) % respBuf.length;
            respCount++;
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ecg", ecgOut);
        out.put("pleth", plethOut);
        out.put("resp", respOut);
        return out;
    }

    /** 快照：按时间顺序导出缓冲里最近的整段窗，看板/REST 直接重绘。 */
    public Map<String, Object> snapshot() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ecg", drain(ecgBuf, ecgCount));
        m.put("pleth", drain(plethBuf, plethCount));
        m.put("resp", drain(respBuf, respCount));
        m.put("ecgHz", ECG_HZ);
        m.put("waveHz", WAVE_HZ);
        return m;
    }

    // ── ECG / PLETH ─────────────────────────────────────────────────────

    /** 返回 [ecg, pleth]，推进一个 ECG 步长。 */
    private double[] sampleEcg(double dt) {
        tSec += dt;
        Rhythm r = rhythm;

        if (r == Rhythm.ASYSTOLE) {
            ecgPhase = 0;
            return new double[]{0.0, 0.0};
        }
        if (r == Rhythm.VFIB) {
            // 室颤：多频随机颤动叠加，无 QRS、无稳定周期
            double v = 0.18 * Math.sin(2 * Math.PI * 3.1 * tSec + 1.3)
                    + 0.12 * Math.sin(2 * Math.PI * 7.7 * tSec + 0.4)
                    + 0.10 * gaussian();
            double pleth = 0.0; // 无有效搏出，血氧脉搏波几乎测不出
            return new double[]{clamp(v, -0.6, 0.6), pleth};
        }

        double period = beatPeriod();
        ecgPhase += dt / period;
        if (ecgPhase >= 1) {
            ecgPhase -= 1;
            onBeatEnd(period);
        }

        double ecg = ecgWave(ecgPhase);
        double pleth = plethWave(ecgPhase);
        return new double[]{ecg, pleth};
    }

    private double beatPeriod() {
        double base = 60.0 / Math.max(hr, 20);
        if (rhythm == Rhythm.AFIB) {
            return currentBeatSec;
        }
        if (rhythm == Rhythm.PVC) {
            return currentBeatSec;
        }
        return base;
    }

    private void onBeatEnd(double basePeriod) {
        beatCount++;
        if (rhythm == Rhythm.PVC) {
            if (!pvcThisBeat && beatCount % pvcEvery == 0) {
                // 早搏提前出现：本拍缩短，下一拍代偿间歇拉长
                pvcThisBeat = true;
                currentBeatSec = basePeriod * 0.82;
                return;
            }
            if (pvcThisBeat) {
                pvcThisBeat = false;
                currentBeatSec = basePeriod * 1.35; // 完全代偿间歇
                return;
            }
        }
        if (rhythm == Rhythm.AFIB) {
            // R-R 绝对不齐：0.72~1.28 倍基础周期
            currentBeatSec = basePeriod * (0.72 + rnd.nextDouble() * 0.56);
        } else {
            currentBeatSec = basePeriod;
        }
    }

    private double ecgWave(double phase) {
        double v = 0.0;
        boolean pvc = rhythm == Rhythm.PVC && pvcThisBeat;

        if (pvc) {
            // 室性早搏：宽大畸形、无相关 P 波、T 波倒置
            v += g(phase, 0.30, 0.030, -0.55);
            v += g(phase, 0.40, 0.035, 0.85);
            v += g(phase, 0.52, 0.030, -0.45);
            v += g(phase, 0.75, 0.050, -0.18);
        } else {
            if (rhythm != Rhythm.AFIB) {
                v += g(phase, 0.16, 0.022, 0.13); // P 波（房颤无 P 波）
            }
            v += g(phase, 0.32, 0.007, -0.10); // Q
            v += g(phase, 0.35, 0.006, 1.00);  // R
            v += g(phase, 0.385, 0.009, -0.22); // S
            v += g(phase, 0.62, 0.050, 0.26);  // T
        }

        if (rhythm == Rhythm.AFIB) {
            // 房颤 f 波：基线低幅快速抖动
            v += 0.035 * Math.sin(2 * Math.PI * 5.5 * tSec) + 0.02 * gaussian();
        }
        // 基线漂移 + 肌电噪声
        v += 0.02 * Math.sin(2 * Math.PI * 0.3 * tSec) + 0.015 * gaussian();
        return clamp(v, -1.5, 1.5);
    }

    private double plethWave(double phase) {
        if (hr <= 0) {
            return 0.0;
        }
        double amp = 0.35 + 0.65 * (spo2 / 100.0);
        // 低氧时脉搏波变钝：第二舒张峰压低
        double dicrotic = spo2 > 90 ? 0.35 : 0.12;
        return amp * (g(phase, 0.10, 0.050, 1.00) + g(phase, 0.30, 0.060, dicrotic));
    }

    // ── RESP ────────────────────────────────────────────────────────────

    private double sampleResp(double dt) {
        if (respPattern == RespPattern.APNEA || rr <= 0) {
            return 0.0;
        }
        respPhase += dt * rr / 60.0;
        double amp = respPattern == RespPattern.TACHYPNEA ? 0.55 : 1.0;
        return clamp(amp * Math.sin(2 * Math.PI * respPhase) + 0.03 * gaussian(), -1, 1);
    }

    // ── 工具 ────────────────────────────────────────────────────────────

    /** 高斯形波：x 位置、宽度 w、幅度 a。 */
    private static double g(double x, double center, double width, double amp) {
        double d = (x - center) / width;
        return amp * Math.exp(-0.5 * d * d);
    }

    private void push(double[] buf, int idx, double v) {
        buf[idx] = v;
    }

    private List<Double> drain(double[] buf, int count) {
        List<Double> out = new ArrayList<>(buf.length);
        // 下一个写槽位：未写满时等于已写点数；写满后按容量取模。从这里绕一圈即时间顺序。
        int writeIdx = count < buf.length ? count : (count % buf.length);
        for (int k = 0; k < buf.length; k++) {
            int pos = (writeIdx + k) % buf.length;
            out.add(round3(buf[pos]));
        }
        return out;
    }

    private double gaussian() {
        return rnd.nextGaussian();
    }

    private static double clamp(double v, double min, double max) {
        return Math.max(min, Math.min(max, v));
    }

    private static double round3(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }
}
