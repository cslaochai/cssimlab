package com.cs.simlab.device.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 模拟器全部可调参数。改 application.yml 即可，不用改代码。
 */
@ConfigurationProperties(prefix = "cs-platform")
public class DevicePlatformProperties {

    /** broker 地址，固定在这台虚拟机上。 */
    private String broker = "tcp://192.168.88.132:1883";

    /** 主题前缀，HIS 侧按同一份契约订阅。 */
    private String topicPrefix = "his/iot";

    /** clientId 前缀，避免和设备真机冲突。 */
    private String clientIdPrefix = "his-simlab";

    /** producer = 造数上报；consumer = 只订阅打印（模拟 HIS 视角）。 */
    private String role = "producer";

    /**
     * 单实例开关：同一 broker 上只允许一个生产者在跑。
     * 两个实例同时跑会把同一批 deviceNo 的两条时间轴交替写进 HIS——载重一秒 0、一秒 10kg，
     * 空闲时间看起来只剩一两秒。调试要故意双开时把它关掉。
     */
    private boolean singleInstance = true;

    /**
     * 离线兜底造数开关，默认关闭。
     * 设备清单以 HIS 台账为准：台账取不到就一台设备都不上，等台账恢复后由绑定巡检自动补上线。
     * 只有明确要脱离 HIS 单独演示设备层时才打开——打开后造出来的设备 HIS 台账里可能并不存在。
     */
    private boolean fallbackDevices = false;

    private int coldchainCount = 6;
    private int infusionCount = 10;
    private int assetCount = 12;

    /** 各类设备上报周期（毫秒），真实设备各不相同的采样率。 */
    private long coldchainIntervalMs = 5_000;
    private long infusionIntervalMs = 2_000;
    private long assetIntervalMs = 15_000;

    /** 冷柜超温上限、下限（℃）。 */
    private double coldchainMaxTemp = 8.0;
    private double coldchainMinTemp = 2.0;

    /** 输液泵允许的速率范围（ml/h）。 */
    private double infusionMaxRate = 300.0;

    /**
     * 输液泵电池放电速率（%/小时，仅在未接市电时）。真实泵满电约能跑 3~4 小时，
     * 默认 30%/h 即 100→0 约 3.3 小时；演示时可用命令行覆盖成 120 快速看到耗尽。
     */
    private double infusionBatteryDrainPerHour = 30.0;

    /** 送回充电桩后的充电速率（%/小时），默认 60%/h，约 1.7 小时充满。 */
    private double infusionBatteryChargePerHour = 60.0;

    /**
     * 物流机器人（送药 AGV）耗电速率，%/小时。演示口径是"一天一充"：4%/h 即满电跑 25 小时；
     * 厂商标称续航 8~10 小时（10~12%/h），这里故意取乐观值，看板上一天下来只掉几个点。
     * 想更贴近真机就调到 10~12，想看"低电回桩"演得快就调到 30。
     */
    private double robotBatteryDrainPerHour = 4.0;

    /** 载重加价：每多 1kg 每小时多耗几个百分点。默认 0.08，满载 12kg 约 5%/h（续航缩到 20 小时）。 */
    private double robotBatteryLoadFactorPerKg = 0.08;

    /** 机器人待命静置（不跑任务）的耗电，%/小时。0.083%/h 即停一整天掉 2%。 */
    private double robotBatteryIdleDrainPerHour = 0.083;

    /** 机器人回桩充电速率（%/小时），75%/h 即 20%→95% 正好 1 小时充满。 */
    private double robotBatteryChargePerHour = 75.0;

    /**
     * 机器人离桩接单阈值（%）：充到此值即可离桩接单，不等充满。
     * 与低电回桩线（20%）拉开 50 个点做滞回，防止「充到 25% 派出、跑两步又回桩」的抖动。
     */
    private double robotBatteryReleasePct = 70.0;

    /** 低电量告警阈值（%）：低于它上报 BATTERY_LOW，护理站开始走换泵流程。 */
    private double infusionLowBatteryPct = 20.0;

    /**
     * 随机种子。0 = 每次启动都不一样（默认）；填正数则同一设备序列可复现，
     * 方便排查"昨天那条告警到底怎么来的"。
     */
    private long seed = 0;

    /**
     * 事件强度倍数。真实医院里压缩机故障、断电是"几天一次"，演示时按 10 倍加速，
     * 一分钟内能看到告警；想要真实节奏就把这里改成 1。
     */
    private double eventScale = 1.0;

    /** 罕见故障（压缩机故障、断电）的加速倍数：真实是几天一次，演示要几分钟一次。 */
    private double faultScale = 60.0;

    /**
     * 患者状态异常强度：每台床旁监护仪每小时进入一次病理状态的次数。
     * 异常体现在指标数值（血压 / 血氧 / 心率 / 体温），不是报文格式，报文始终完整可用。
     */
    private double monitorVitalAbnormalPerHour = 0.6;

    /** 床垫患者的体征异常强度：每床每小时进入一次心率/呼吸异常状态的次数。 */
    private double bedVitalAbnormalPerHour = 0.5;

    /** 监护仪是否生成并上报 ECG/呼吸/脉搏波波形（独立 /wave 主题，不进数值遥测）。 */
    private boolean monitorWaveEnabled = true;

    /** 波形批次周期（毫秒）：每批上报一批高频采样点；ECG 等效 100Hz，呼吸/脉搏波 20Hz。 */
    private long monitorWaveIntervalMs = 200;

    /**
     * 事件强度，按"每小时/每天发生多少次"配，代码里再按采样周期换成每 tick 的概率。
     * 语义比"每个 tick 多少概率"清楚：改采样频率不会改变告警频率。
     */
    private double coldchainDoorPerHour = 12;
    private double coldchainCompressorFaultPerDay = 0.5;
    private double infusionOcclusionPerHour = 1.5;
    private double infusionPowerLossPerDay = 1.0;
    private double assetMovePerHour = 0.08;

    /**
     * 扩展设备：按类型配数量与采样周期，键就是主题里的 deviceType（env / gas / bed /
     * dialysis / cabinet / monitor / uv / robot）。加新场景不用改代码结构，先在 yml 里加一行。
     */
    private Map<String, DeviceSpec> extraDevices = new LinkedHashMap<>();

    public static class DeviceSpec {
        private int count = 0;
        private long intervalMs = 10_000;

        public int getCount() {
            return count;
        }

        public void setCount(int count) {
            this.count = count;
        }

        public long getIntervalMs() {
            return intervalMs;
        }

        public void setIntervalMs(long intervalMs) {
            this.intervalMs = intervalMs;
        }
    }

    public Map<String, DeviceSpec> getExtraDevices() {
        return extraDevices;
    }

    public void setExtraDevices(Map<String, DeviceSpec> extraDevices) {
        this.extraDevices = extraDevices;
    }

    public String getBroker() {
        return broker;
    }

    public void setBroker(String broker) {
        this.broker = broker;
    }

    public String getTopicPrefix() {
        return topicPrefix;
    }

    public void setTopicPrefix(String topicPrefix) {
        this.topicPrefix = topicPrefix;
    }

    public String getClientIdPrefix() {
        return clientIdPrefix;
    }

    public void setClientIdPrefix(String clientIdPrefix) {
        this.clientIdPrefix = clientIdPrefix;
    }

    public String getRole() {
        return role;
    }

    public boolean isSingleInstance() {
        return singleInstance;
    }

    public void setSingleInstance(boolean singleInstance) {
        this.singleInstance = singleInstance;
    }

    public boolean isFallbackDevices() {
        return fallbackDevices;
    }

    public void setFallbackDevices(boolean fallbackDevices) {
        this.fallbackDevices = fallbackDevices;
    }

    public void setRole(String role) {
        this.role = role;
    }

    public int getColdchainCount() {
        return coldchainCount;
    }

    public void setColdchainCount(int coldchainCount) {
        this.coldchainCount = coldchainCount;
    }

    public int getInfusionCount() {
        return infusionCount;
    }

    public void setInfusionCount(int infusionCount) {
        this.infusionCount = infusionCount;
    }

    public int getAssetCount() {
        return assetCount;
    }

    public void setAssetCount(int assetCount) {
        this.assetCount = assetCount;
    }

    public long getColdchainIntervalMs() {
        return coldchainIntervalMs;
    }

    public void setColdchainIntervalMs(long coldchainIntervalMs) {
        this.coldchainIntervalMs = coldchainIntervalMs;
    }

    public long getInfusionIntervalMs() {
        return infusionIntervalMs;
    }

    public void setInfusionIntervalMs(long infusionIntervalMs) {
        this.infusionIntervalMs = infusionIntervalMs;
    }

    public long getAssetIntervalMs() {
        return assetIntervalMs;
    }

    public void setAssetIntervalMs(long assetIntervalMs) {
        this.assetIntervalMs = assetIntervalMs;
    }

    public double getColdchainMaxTemp() {
        return coldchainMaxTemp;
    }

    public void setColdchainMaxTemp(double coldchainMaxTemp) {
        this.coldchainMaxTemp = coldchainMaxTemp;
    }

    public double getColdchainMinTemp() {
        return coldchainMinTemp;
    }

    public void setColdchainMinTemp(double coldchainMinTemp) {
        this.coldchainMinTemp = coldchainMinTemp;
    }

    public double getInfusionMaxRate() {
        return infusionMaxRate;
    }

    public void setInfusionMaxRate(double infusionMaxRate) {
        this.infusionMaxRate = infusionMaxRate;
    }

    public double getInfusionBatteryDrainPerHour() {
        return infusionBatteryDrainPerHour;
    }

    public void setInfusionBatteryDrainPerHour(double infusionBatteryDrainPerHour) {
        this.infusionBatteryDrainPerHour = infusionBatteryDrainPerHour;
    }

    public double getInfusionBatteryChargePerHour() {
        return infusionBatteryChargePerHour;
    }

    public void setInfusionBatteryChargePerHour(double infusionBatteryChargePerHour) {
        this.infusionBatteryChargePerHour = infusionBatteryChargePerHour;
    }

    public double getRobotBatteryDrainPerHour() {
        return robotBatteryDrainPerHour;
    }

    public void setRobotBatteryDrainPerHour(double robotBatteryDrainPerHour) {
        this.robotBatteryDrainPerHour = robotBatteryDrainPerHour;
    }

    public double getRobotBatteryLoadFactorPerKg() {
        return robotBatteryLoadFactorPerKg;
    }

    public void setRobotBatteryLoadFactorPerKg(double robotBatteryLoadFactorPerKg) {
        this.robotBatteryLoadFactorPerKg = robotBatteryLoadFactorPerKg;
    }

    public double getRobotBatteryIdleDrainPerHour() {
        return robotBatteryIdleDrainPerHour;
    }

    public void setRobotBatteryIdleDrainPerHour(double robotBatteryIdleDrainPerHour) {
        this.robotBatteryIdleDrainPerHour = robotBatteryIdleDrainPerHour;
    }

    public double getRobotBatteryChargePerHour() {
        return robotBatteryChargePerHour;
    }

    public void setRobotBatteryChargePerHour(double robotBatteryChargePerHour) {
        this.robotBatteryChargePerHour = robotBatteryChargePerHour;
    }

    public double getRobotBatteryReleasePct() {
        return robotBatteryReleasePct;
    }

    public void setRobotBatteryReleasePct(double robotBatteryReleasePct) {
        this.robotBatteryReleasePct = robotBatteryReleasePct;
    }

    public double getInfusionLowBatteryPct() {
        return infusionLowBatteryPct;
    }

    public void setInfusionLowBatteryPct(double infusionLowBatteryPct) {
        this.infusionLowBatteryPct = infusionLowBatteryPct;
    }

    public long getSeed() {
        return seed;
    }

    public void setSeed(long seed) {
        this.seed = seed;
    }

    public double getEventScale() {
        return eventScale;
    }

    public void setEventScale(double eventScale) {
        this.eventScale = eventScale;
    }

    public double getFaultScale() {
        return faultScale;
    }

    public void setFaultScale(double faultScale) {
        this.faultScale = faultScale;
    }

    public double getMonitorVitalAbnormalPerHour() {
        return monitorVitalAbnormalPerHour;
    }

    public void setMonitorVitalAbnormalPerHour(double monitorVitalAbnormalPerHour) {
        this.monitorVitalAbnormalPerHour = monitorVitalAbnormalPerHour;
    }

    public double getBedVitalAbnormalPerHour() {
        return bedVitalAbnormalPerHour;
    }

    public void setBedVitalAbnormalPerHour(double bedVitalAbnormalPerHour) {
        this.bedVitalAbnormalPerHour = bedVitalAbnormalPerHour;
    }

    public boolean isMonitorWaveEnabled() {
        return monitorWaveEnabled;
    }

    public void setMonitorWaveEnabled(boolean monitorWaveEnabled) {
        this.monitorWaveEnabled = monitorWaveEnabled;
    }

    public long getMonitorWaveIntervalMs() {
        return monitorWaveIntervalMs;
    }

    public void setMonitorWaveIntervalMs(long monitorWaveIntervalMs) {
        this.monitorWaveIntervalMs = monitorWaveIntervalMs;
    }

    public double getColdchainDoorPerHour() {
        return coldchainDoorPerHour;
    }

    public void setColdchainDoorPerHour(double coldchainDoorPerHour) {
        this.coldchainDoorPerHour = coldchainDoorPerHour;
    }

    public double getColdchainCompressorFaultPerDay() {
        return coldchainCompressorFaultPerDay;
    }

    public void setColdchainCompressorFaultPerDay(double coldchainCompressorFaultPerDay) {
        this.coldchainCompressorFaultPerDay = coldchainCompressorFaultPerDay;
    }

    public double getInfusionOcclusionPerHour() {
        return infusionOcclusionPerHour;
    }

    public void setInfusionOcclusionPerHour(double infusionOcclusionPerHour) {
        this.infusionOcclusionPerHour = infusionOcclusionPerHour;
    }

    public double getInfusionPowerLossPerDay() {
        return infusionPowerLossPerDay;
    }

    public void setInfusionPowerLossPerDay(double infusionPowerLossPerDay) {
        this.infusionPowerLossPerDay = infusionPowerLossPerDay;
    }

    public double getAssetMovePerHour() {
        return assetMovePerHour;
    }

    public void setAssetMovePerHour(double assetMovePerHour) {
        this.assetMovePerHour = assetMovePerHour;
    }
}




