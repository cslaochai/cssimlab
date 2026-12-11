package com.cs.simlab.device.device;

import com.cs.simlab.device.config.DevicePlatformProperties;
import com.fasterxml.jackson.databind.JsonNode;
import org.eclipse.paho.client.mqttv3.MqttException;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;

/**
 * 床旁输液泵：<b>插电款</b>，内置电池只做后备。
 * <ul>
 *   <li>接着市电：电池常年满电，只有涓流维持，正常使用不会"用着用着没电"；</li>
 *   <li>拔掉市电（转运、插座松脱、病区停电）：转电池供电，按放电速率掉电，到 20% 报低电、
 *       到 0 停机——这才是真实会出现的"泵没电了"；</li>
 *   <li>换下来的泵送设备科，插上插座就恢复，不需要"充电桩"这种设备。</li>
 * </ul>
 * 液量按真实速率折算，阻塞/断电按概率随机发生；一瓶输完会等护士换瓶后继续，长期跑不会停。
 */
public class InfusionDevice extends DeviceRuntime {

    private final String bed;

    /** 事件强度按"每小时/每天几次"配，换算成本设备的每 tick 概率。 */
    private final double occlusionProb;
    private final double powerLossProb;

    private double rate;          // ml/h
    private double remaining;     // ml
    /** 内置后备电池电量：接市电时保持满电，拔电后才开始放。 */
    private double battery = 100;
    /** 是否接着市电（插电款设备的常态；拔掉才用电池）。 */
    private boolean mains = true;
    private boolean lowNotified;
    private boolean emptyNotified;
    private boolean batteryDead;
    private long occludedUntil;
    private boolean occludedBefore;
    private boolean stopped;
    private boolean nearEmptyNotified;
    private boolean doneNotified;
    /** 输空时刻：输空后泵一直停着等护士换瓶，这个时间就是「等待换瓶」的起点。 */
    private long doneAt;
    /** 已下机、在设备科待用：只报电量，不再推进输液。 */
    private boolean retired;

    public InfusionDevice(DevicePlatformProperties props, ScheduledExecutorService scheduler,
                          String id, String bed, double rate, double remaining) throws MqttException {
        super(props, scheduler, "infusion", id, props.getInfusionIntervalMs());
        this.bed = bed;
        this.rate = rate;
        this.remaining = remaining;
        this.battery = 100;
        this.occlusionProb = probPerTick(props.getInfusionOcclusionPerHour(), false, props.getEventScale());
        this.powerLossProb = probPerTick(props.getInfusionPowerLossPerDay(), true, props.getFaultScale());
        declarePower("mains_backup", "插电+后备电池");
    }

    @Override
    public Integer batteryPct() {
        return (int) Math.round(battery);
    }

    @Override
    public Map<String, Object> snapshot() {
        Map<String, Object> m = new LinkedHashMap<>(super.snapshot());
        m.put("mains", mains);          // 市电是否接着：插电款的重点在这里，不在电量
        m.put("retired", retired);
        return m;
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

        // 已下机在设备科待用：插着电、只报电量
        if (retired) {
            if (mains && battery < 100) {
                battery = Math.min(100, battery + props.getInfusionBatteryChargePerHour() * seconds / 3600.0);
                if (battery >= 100) {
                    lowNotified = false;
                }
            }
            updateState("IDLE");
            publishTelemetry(batteryMetrics(0), null, null);
            return;
        }

        // 插电款常态：市电在，电池只是涓流维持；拔掉电源才用电池
        if (mains && battery < 100) {
            battery = Math.min(100, battery + props.getInfusionBatteryChargePerHour() * seconds / 3600.0);
            if (battery > props.getInfusionLowBatteryPct() + 1) {
                lowNotified = false;
            }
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

        // 输完 → 停在 DONE 等换瓶。泵不会自己续上：真实泵输空就停，等护士到床旁换袋、
        // 按「继续」才恢复。这里把「按继续」翻译成 HIS 下行的 BAG_CHANGED 指令，见 onCommand。
        if (remaining <= 0) {
            if (!doneNotified) {
                doneNotified = true;
                doneAt = now;
                publishEvent("INFUSION_DONE", "剩余液量耗尽，等待换瓶", 2);
            }
        }

        if (remaining > 0 && remaining <= 20 && !nearEmptyNotified) {
            nearEmptyNotified = true;
            publishEvent("NEAR_EMPTY", "剩余液量不足 20ml，请准备换瓶", 1);
        }

        // 电池放电：只有拔掉市电才会放，耗尽即停机（真实泵掉电会直接停泵）
        if (!mains && !batteryDead) {
            double drain = props.getInfusionBatteryDrainPerHour() * seconds / 3600.0;
            battery = Math.max(0, battery - drain);
            if (battery <= props.getInfusionLowBatteryPct() && !lowNotified) {
                lowNotified = true;
                publishEvent("BATTERY_LOW",
                        String.format("市电已断开，后备电池 %d%%，请接回电源或换泵", (int) Math.round(battery)), 2);
            }
            if (battery <= 0 && !emptyNotified) {
                batteryDead = true;
                emptyNotified = true;
                publishEvent("BATTERY_EMPTY", "后备电池耗尽，泵已停机，输液中断", 3);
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
        if (doneNotified) {
            // 等待换瓶时长：看板上能直接看出「这台泵空了几分钟」，也方便算响应时长
            values.put("waitingSec", Math.max(0, (now - doneAt) / 1000));
        }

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

    /** 强制把电量打到某个值：演示前要先 unplug，插着市电的泵电量本来就该是满的。 */
    public synchronized void setBattery(double pct) {
        this.battery = Math.max(0, Math.min(100, pct));
        this.lowNotified = false;
        this.emptyNotified = false;
        this.batteryDead = false;
        this.stopped = false;
    }

    /** 拔掉市电：转后备电池供电，开始放电（转运、插座被拔、病区停电）。 */
    public synchronized void unplug(String reason) {
        if (!mains) {
            return;
        }
        mains = false;
        publishEvent("POWER_LOST", reason == null ? "市电断开，转后备电池供电" : reason, 2);
    }

    /** 接回市电：电池回充，电量低导致的停机也随之解除。 */
    public synchronized void plugIn(String reason) {
        if (mains) {
            return;
        }
        mains = true;
        batteryDead = false;
        stopped = false;
        publishEvent("POWER_BACK", reason == null ? "已接回市电，电池回充" : reason, 1);
        updateState("RUNNING");
    }

    /** 换机下机：拔管下机、送设备科，插在设备科插座上养护，等下一次申领。 */
    public synchronized void swapOut(String reason) {
        if (retired) {
            return;
        }
        retired = true;
        mains = true;
        stopped = true;
        batteryDead = false;
        occludedUntil = 0;
        publishEvent("SWAP_OUT", reason, 1);
        updateState("IDLE");
    }

    /** 设备科再次发放：清掉下机状态，插电上岗，按新速率/余量继续。 */
    public synchronized void recommission(double rate, double remaining) {
        this.rate = rate;
        this.remaining = remaining;
        this.retired = false;
        this.mains = true;
        this.stopped = false;
        this.batteryDead = false;
        this.occludedUntil = 0;
        this.lowNotified = false;
        this.emptyNotified = false;
        this.doneNotified = false;
        this.doneAt = 0;
        this.nearEmptyNotified = false;
        this.battery = 100;
        updateState("RUNNING");
    }

    @Override
    public Map<String, Object> checkpoint() {
        Map<String, Object> cp = new LinkedHashMap<>(super.checkpoint());
        cp.put("rate", round1(rate));
        cp.put("remaining", round1(remaining));
        cp.put("mains", mains);
        cp.put("stopped", stopped);
        cp.put("batteryDead", batteryDead);
        cp.put("occludedUntil", occludedUntil);
        cp.put("occludedBefore", occludedBefore);
        cp.put("retired", retired);
        cp.put("doneNotified", doneNotified);
        cp.put("doneAt", doneAt);
        cp.put("nearEmptyNotified", nearEmptyNotified);
        cp.put("lowNotified", lowNotified);
        cp.put("emptyNotified", emptyNotified);
        return cp;
    }

    @Override
    public boolean restoreCheckpoint(Map<String, Object> cp) {
        if (cp == null || cp.isEmpty()) {
            return false;
        }
        try {
            this.rate = cpDbl(cp, "rate", this.rate);
            this.remaining = cpDbl(cp, "remaining", this.remaining);
            this.mains = cpBool(cp, "mains", this.mains);
            this.stopped = cpBool(cp, "stopped", this.stopped);
            this.batteryDead = cpBool(cp, "batteryDead", this.batteryDead);
            this.occludedUntil = cpLong(cp, "occludedUntil", this.occludedUntil);
            this.occludedBefore = cpBool(cp, "occludedBefore", this.occludedBefore);
            this.retired = cpBool(cp, "retired", this.retired);
            this.doneNotified = cpBool(cp, "doneNotified", this.doneNotified);
            this.doneAt = cpLong(cp, "doneAt", this.doneAt);
            this.nearEmptyNotified = cpBool(cp, "nearEmptyNotified", this.nearEmptyNotified);
            this.lowNotified = cpBool(cp, "lowNotified", this.lowNotified);
            this.emptyNotified = cpBool(cp, "emptyNotified", this.emptyNotified);
            Object bat = cp.get("battery");
            if (bat instanceof Number n) {
                this.battery = n.doubleValue();
            }
            return true;
        } catch (Exception e) {
            log.warn("{} 检查点恢复失败，按初始态上线", id, e);
            return false;
        }
    }

    public synchronized double batteryLevel() {
        return battery;
    }

    public boolean isMains() {
        return mains;
    }

    public boolean isRetired() {
        return retired;
    }

    /** 演示/联调用：把余量压到指定值，不做任何「换瓶」动作，下一 tick 按真实速率继续滴。 */
    public synchronized void setRemaining(double ml) {
        this.remaining = Math.max(0, Math.min(1000, ml));
        this.stopped = false;
        if (this.remaining > 20) {
            this.nearEmptyNotified = false;
            this.doneNotified = false;
            this.doneAt = 0;
        }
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
    public String locationLabel() {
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
            case "BAG_CHANGED" -> {
                // 护士换完瓶、在 HIS 上点了「执行换瓶」，HIS 才下发这条指令。
                // 泵不认识「护士是谁」，只认「新袋多少毫升」——患者归属与换瓶记录都在 HIS。
                if (retired) {
                    publishAck(requestId, false, "设备已下机送设备科，不接受换瓶");
                    return;
                }
                if (batteryDead) {
                    publishAck(requestId, false, "后备电池耗尽，需接回市电后恢复输注");
                    return;
                }
                JsonNode body = payload.path("payload");
                double bag = body.path("newBagVolumeMl").asDouble(Double.NaN);
                if (Double.isNaN(bag)) {
                    bag = payload.path("newBagVolumeMl").asDouble(Double.NaN);
                }
                if (Double.isNaN(bag)) {
                    bag = value;
                }
                if (Double.isNaN(bag) || bag <= 0 || bag > 1000) {
                    publishAck(requestId, false, "新袋容量不合法（允许 1~1000 ml）");
                    return;
                }
                remaining = bag;
                doneNotified = false;
                doneAt = 0;
                nearEmptyNotified = false;
                stopped = false;
                updateState("RUNNING");
                publishEvent("BAG_REPLACED",
                        String.format("护士已更换输液瓶（%d ml 新袋），余量 %.0f ml", (int) bag, remaining), 1);
                publishAck(requestId, true, "已更换新袋 " + (int) bag + " ml，恢复输注");
            }
            default -> publishAck(requestId, false, "未知指令 " + cmd);
        }
    }
}



