package com.cs.simlab.device.device;

import com.cs.simlab.device.config.DevicePlatformProperties;
import com.fasterxml.jackson.databind.JsonNode;
import org.eclipse.paho.client.mqttv3.MqttException;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;

/**
 * 除颤监护仪 / 公共 AED。
 * <p>
 * 这类设备平时不工作，价值全在"随时可用"：自检是否通过、电池还剩多少、电极片还有几天过期。
 * 因此模型不去模拟波形，只维护可用性状态；AED 电池是不换电的锂电池，按天缓慢下降。
 */
public class DefibrillatorDevice extends DeviceRuntime {

    private final String location;
    private final boolean publicAed;

    private final double selftestProb;
    private final double shockProb;

    private boolean selfTestOk = true;
    private long selfTestFailUntil;
    private double batteryLevel;
    private int padExpiryDays;
    private int shockCount;
    private boolean lowBatteryNotified;

    public DefibrillatorDevice(DevicePlatformProperties props, ScheduledExecutorService scheduler,
                               String id, String location, long intervalMs, boolean publicAed) throws MqttException {
        super(props, scheduler, "defibrillator", id, intervalMs);
        this.location = location;
        this.publicAed = publicAed;
        this.selftestProb = probPerTick(publicAed ? 1.0 : 0.5, true, props.getFaultScale());
        this.shockProb = probPerTick(publicAed ? 0.2 : 2.0, true, props.getEventScale());
        this.batteryLevel = publicAed ? 88 + rnd.nextInt(12) : 100;
        this.padExpiryDays = publicAed ? 30 + rnd.nextInt(150) : 60 + rnd.nextInt(120);
        this.shockCount = rnd.nextInt(4);
        declarePower(publicAed ? "battery" : "mains_backup", publicAed ? "电池（定期更换）" : "插电+后备电池");
    }

    @Override
    protected Map<String, Object> statusExtra() {
        Map<String, Object> m = new LinkedHashMap<>(super.statusExtra());
        m.put("location", location);
        m.put("publicAed", publicAed);
        return m;
    }

    @Override
    public Integer batteryPct() {
        return (int) Math.round(batteryLevel);
    }

    @Override
    protected void step() {
        long now = System.currentTimeMillis();
        // 自检失败：真实设备每天自检一次，失败要设备科当天处理
        if (!selfTestOk && now > selfTestFailUntil) {
            selfTestOk = true;
            publishEvent("SELFTEST_FAILED", "自检恢复正常", 1);
        }
        if (selfTestOk && chance(selftestProb)) {
            selfTestOk = false;
            selfTestFailUntil = now + rnd.nextLong(120_000, 600_000);
            publishEvent("SELFTEST_FAILED", (publicAed ? "AED" : "除颤仪") + "每日自检未通过，需现场检查", 2);
        }

        // 电极片到期：到期前 7 天提醒一次，到期后再报一次
        if (padExpiryDays == 7) {
            publishEvent("PAD_EXPIRED", "除颤电极片剩余 7 天到期", 1);
        }
        if (padExpiryDays == 0) {
            publishEvent("PAD_EXPIRED", "除颤电极片已过期，禁止使用", 2);
        }

        // AED 电池按天下降；插电款电池恒为满电。一天只掉 0.3%，必须用浮点累计，
        // 否则每 tick 四舍五入回 100 永远掉不下来。
        if (publicAed) {
            double perTick = 100.0 / (365.0 * 24 * 3600 * 1000.0 / intervalMs);
            batteryLevel = Math.max(0, batteryLevel - perTick);
            int pct = (int) Math.round(batteryLevel);
            if (!lowBatteryNotified && pct < 20) {
                lowBatteryNotified = true;
                publishEvent("BATTERY_LOW", "AED 电池剩余低于 20%，请安排更换", 2);
            }
        }

        if (chance(shockProb)) {
            shockCount++;
            publishEvent("SHOCK_DELIVERED", "设备放电一次（累计 " + shockCount + " 次）", 1);
        }

        // 电极片按天倒计时：一天一次的事件概率折算到每个采样周期
        double ticksPerDay = 24 * 3600 * 1000.0 / intervalMs;
        if (padExpiryDays > 0 && chance(1.0 / ticksPerDay)) {
            padExpiryDays--;
        }

        updateState(selfTestOk ? "IDLE" : "ALARM");

        Map<String, Object> values = new LinkedHashMap<>();
        values.put("selfTestOk", selfTestOk);
        values.put("battery", batteryPct());
        values.put("padExpiryDays", padExpiryDays);
        values.put("shockCount", shockCount);
        values.put("standby", true);
        publishTelemetry(values, selfTestOk ? null : "SELFTEST_FAILED", selfTestOk ? null : 2);
    }

    @Override
    protected void onCommand(JsonNode payload) {
        String requestId = payload.path("requestId").asText(null);
        publishAck(requestId, false, "除颤仪不接受远程控制，现场操作");
    }
}
