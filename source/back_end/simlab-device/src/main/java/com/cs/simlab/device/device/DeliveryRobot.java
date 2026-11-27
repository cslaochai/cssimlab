package com.cs.simlab.device.device;

import com.cs.simlab.device.config.DevicePlatformProperties;
import com.fasterxml.jackson.databind.JsonNode;
import org.eclipse.paho.client.mqttv3.MqttException;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;

/**
 * 物流机器人 / 送药 AGV：任务单、楼层节点、电量、载重、里程、乘梯排队。
 * <p>
 * 真实场景里最烦人的不是电量，是等电梯和走廊被挡：药库/静配在地下 B1，病区在 6~15 楼，
 * 一趟配送 6~10 分钟，其中两三分钟耗在梯口和轿厢里。所以这里把"任务单"和"电梯排队"
 * 当成一等公民：任务从哪来、送什么、几号箱、谁签收、上几楼、排队多久、被拖长了多少，
 * 全部落进事件，HIS 侧看得到、算得出。
 * <p>
 * 电量按"时间 × 载重"折算：空载行进一个速率，每多 1kg 再加一点，跑得远自然跑得久、耗得多。
 */
public class DeliveryRobot extends DeviceRuntime {

    /** 楼层节点：药库在 B1（-1），病区按任务随机。 */
    private static final int BASE_FLOOR = -1;
    private static final String BASE_LABEL = "B1";
    private static final int[] DEST_FLOORS = {6, 8, 10, 12, 15};

    /** 段长（米）：药房→梯厅、梯厅→轿厢、出梯→走廊、走廊→护士站。1 m/s 巡航，段时长由此推出。 */
    private static final double[] LEG_METERS = {60, 15, 15, 45};
    private static final double SPEED_MPS = 1.0;

    /** 装货半分钟，护士站签收 20 秒。 */
    private static final long LOAD_MS = 30_000;
    private static final long SIGN_MS = 20_000;

    /** 电梯：开关门+启停 20 秒，每过一层 8 秒；排队另外算。 */
    private static final long ELEVATOR_BASE_SEC = 20;
    private static final long ELEVATOR_SEC_PER_FLOOR = 8;
    /** 每层楼按 6 米"等效水平距离"计入里程与耗电。 */
    private static final double METERS_PER_FLOOR = 6;

    /**
     * 任务品类：真实医院物流机器人最高频的就是这几类。封闭药箱单趟 3~12kg，
     * 高警示药品走锁控箱，器械包走无菌箱——重量与路线都不同。
     */
    private record Goods(String type, String item, String from, String dispatcher, double kgMin, double kgMax) {
    }

    private static final Goods[] GOODS = {
            new Goods("药品", "0.9%氯化钠注射液 250ml×24 瓶", "静配中心", "静配中心 张静", 6, 10),
            new Goods("药品", "注射用头孢曲松钠 1g×40 支", "住院药房", "住院药房 李海燕", 3, 6),
            new Goods("药品", "高警示药品 胰岛素笔芯×10 支（锁控箱）", "住院药房", "住院药房 周凯", 3, 5),
            new Goods("标本", "生化标本 32 管（冷链箱）", "检验科", "检验科 周敏", 4, 7),
            new Goods("耗材", "一次性输液器 200 支", "中心库房", "库房 赵磊", 5, 9),
            new Goods("器械包", "腹腔镜器械包 2 包（无菌）", "消毒供应中心", "CSSD 孙倩", 8, 12),
            new Goods("被服", "值班被服 6 套", "洗涤中心", "洗涤中心 何军", 9, 12),
    };

    private static final String[] SIGNERS = {"12F 护士站 王丽", "12F 护士站 陈曦", "12F 护士站 刘芳"};

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final String homeArea;
    private int node;
    private double battery = 85;
    private double loadKg;
    private String taskState = "IDLE";
    private double odometer;

    // ===== 任务单：下单人、货物、箱号、签收人、目标楼层 =====
    private long taskSeq;
    private String orderNo;
    private Goods goods;
    private String boxNo;
    private String signer;
    private int destFloor;
    private String[] route;
    private long taskStartAt;
    private double odometerAtStart;
    private long elevatorWaitedMs;
    private long elevatorQueueMs;
    private long elevatorRideMs;

    // ===== 时序：所有阶段按"到点推进"，不按"每个 tick 掷骰子"，排队多久都不会被采样频率带偏 =====
    private long stageDeadline;
    private long nextHopAt;
    private long elevatorStartAt;

    public DeliveryRobot(DevicePlatformProperties props, ScheduledExecutorService scheduler, String id,
                         String homeArea, long intervalMs) throws MqttException {
        super(props, scheduler, "robot", id, intervalMs);
        this.homeArea = homeArea;
        this.node = 0;
        this.route = routeOf(6);
        this.stageDeadline = System.currentTimeMillis() + 5_000;
        declarePower("battery_dock", "电池·回桩充电");
    }

    private static String[] routeOf(int floor) {
        return new String[]{BASE_LABEL + " 药房", BASE_LABEL + " 电梯厅", "1 号电梯", floor + "F 走廊", floor + "F 护士站"};
    }

    @Override
    public Integer batteryPct() {
        return (int) Math.round(battery);
    }

    /** 机器人不换电，电量低是自己回桩充电；这里只是把演示用的电量压下去。 */
    public synchronized void setBattery(double pct) {
        this.battery = Math.max(0, Math.min(100, pct));
    }

    @Override
    protected Map<String, Object> statusExtra() {
        Map<String, Object> m = new LinkedHashMap<>(super.statusExtra());
        m.put("homeArea", homeArea);
        m.put("route", String.join(" → ", route));
        return m;
    }

    @Override
    protected void step() {
        long now = System.currentTimeMillis();

        switch (taskState) {
            case "IDLE" -> {
                if (now >= stageDeadline) {
                    startTask(now);
                }
            }
            case "LOADING" -> {
                if (now >= stageDeadline) {
                    taskState = "DELIVERING";
                    node = 0;
                    nextHopAt = now + hopMs(node);
                }
            }
            case "DELIVERING" -> {
                if (now < nextHopAt) {
                    break;
                }
                if (node == 2) {
                    // 梯口排队 + 乘梯：B1 到 12F 光坐梯就要两分钟，被占着还得再等
                    elevatorQueueMs = elevatorQueueMs();
                    elevatorRideMs = elevatorRideMs();
                    elevatorStartAt = now;
                    stageDeadline = now + elevatorQueueMs + elevatorRideMs;
                    taskState = "WAITING_ELEVATOR";
                    Map<String, Object> extra = new LinkedHashMap<>();
                    extra.put("orderNo", orderNo);
                    extra.put("fromFloor", BASE_LABEL);
                    extra.put("toFloor", destFloor + "F");
                    extra.put("queueSec", elevatorQueueMs / 1000);
                    extra.put("rideSec", elevatorRideMs / 1000);
                    extra.put("expectWaitSec", (elevatorQueueMs + elevatorRideMs) / 1000);
                    publishEvent("ELEVATOR_WAIT", String.format(
                            "任务单 %s：1 号电梯排队 %d 秒，乘梯 %s→%dF 约 %d 秒，本趟配送顺延 %d 秒",
                            orderNo, elevatorQueueMs / 1000, BASE_LABEL, destFloor,
                            elevatorRideMs / 1000, (elevatorQueueMs + elevatorRideMs) / 1000), 1, extra);
                    break;
                }
                node = Math.min(node + 1, route.length - 1);
                advance(LEG_METERS[Math.min(Math.max(node - 1, 0), LEG_METERS.length - 1)]);
                nextHopAt = now + hopMs(node);
                if (node >= route.length - 1) {
                    taskState = "SIGNING";
                    stageDeadline = now + SIGN_MS;
                }
            }
            case "WAITING_ELEVATOR" -> {
                if (now >= stageDeadline) {
                    elevatorWaitedMs += now - elevatorStartAt;
                    node = Math.min(node + 1, route.length - 1);
                    // 出梯这一跳要把垂直里程（每层 6 米）和"梯厅→走廊"那段一起记上
                    advance(METERS_PER_FLOOR * (destFloor - BASE_FLOOR) + LEG_METERS[2]);
                    taskState = "DELIVERING";
                    nextHopAt = now + hopMs(node);
                }
            }
            case "SIGNING" -> {
                if (now >= stageDeadline) {
                    finishTask(now);
                }
            }
            case "RETURNING" -> {
                if (now >= nextHopAt) {
                    // 返程也计里程（同一条走廊走回来），只是不算进这一单的配送里程
                    advance(LEG_METERS[Math.min(Math.max(node - 1, 0), LEG_METERS.length - 1)]);
                    node = Math.max(node - 1, 0);
                    // 空载返程走得快一点，不背货、不用停站签收
                    nextHopAt = now + 20_000 + rnd.nextInt(9) * 1000L;
                    if (node == 0) {
                        taskState = "IDLE";
                        stageDeadline = now + idleMs();
                        loadKg = 0;
                        route = routeOf(6);
                    }
                }
            }
            case "CHARGING" -> {
                battery = Math.min(100, battery + perTick(props.getRobotBatteryChargePerHour() / 60.0));
                if (battery >= 95) {
                    taskState = "IDLE";
                    stageDeadline = now + idleMs();
                    publishEvent("CHARGE_COMPLETE", "充电完成，" + (int) battery + "%", 1);
                }
            }
            default -> taskState = "IDLE";
        }

        drain();
        publishTick();
    }

    private void advance(double meters) {
        odometer = round1(odometer + meters);
    }

    // ================= 任务单 =================

    private void startTask(long now) {
        goods = GOODS[rnd.nextInt(GOODS.length)];
        destFloor = DEST_FLOORS[rnd.nextInt(DEST_FLOORS.length)];
        route = routeOf(destFloor);
        orderNo = "T" + LocalDate.now().format(DAY) + "-" + String.format("%03d", ++taskSeq);
        boxNo = "BX-" + orderNo.substring(1);
        signer = signerOf(destFloor);
        loadKg = round1(rnd.nextDouble(goods.kgMin(), goods.kgMax()));
        taskStartAt = now;
        odometerAtStart = odometer;
        elevatorWaitedMs = 0;
        node = 0;
        taskState = "LOADING";
        stageDeadline = now + LOAD_MS;

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("orderNo", orderNo);
        data.put("goodsType", goods.type());
        data.put("goods", goods.item());
        data.put("from", BASE_LABEL + " " + goods.from());
        data.put("to", destFloor + "F 护士站");
        data.put("boxNo", boxNo);
        data.put("dispatcher", goods.dispatcher());
        data.put("signer", signer);
        data.put("loadKg", loadKg);
        data.put("route", String.join(" → ", route));

        publishEvent("TASK_START", String.format(
                "任务单 %s 已生成｜%s %s → %dF 护士站｜%s %s｜药箱 %s｜下单人 %s｜载重 %.1fkg｜待签收 %s",
                orderNo, BASE_LABEL, goods.from(), destFloor, goods.type(), goods.item(),
                boxNo, goods.dispatcher(), loadKg, signer), 1, data);
    }

    private void finishTask(long now) {
        long totalSec = Math.max(1, (now - taskStartAt) / 1000);
        double meters = round1(odometer - odometerAtStart);
        taskState = "RETURNING";
        node = route.length - 1;
        nextHopAt = now + hopMs(node);
        loadKg = 0;

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("orderNo", orderNo);
        data.put("signer", signer);
        data.put("boxNo", boxNo);
        data.put("totalSec", totalSec);
        data.put("elevatorSec", elevatorWaitedMs / 1000);
        data.put("queueSec", elevatorQueueMs / 1000);
        data.put("rideSec", elevatorRideMs / 1000);
        data.put("odometerM", meters);

        publishEvent("TASK_COMPLETE", String.format(
                "任务单 %s 已签收｜签收人 %s｜全程 %s（其中乘梯 %s：排队 %d 秒 + 运行 %d 秒）｜里程 %.0f 米",
                orderNo, signer, duration(totalSec), duration(elevatorWaitedMs / 1000),
                elevatorQueueMs / 1000, elevatorRideMs / 1000, meters), 1, data);
    }

    // ================= 电量 =================

    /*
     * 电量模型：按"时间 × 载重"折算，不按"每次上报扣一个固定值"。
     * 空载行进 4.2%/h（满电连续跑 24 小时），每多 1kg 多 0.08%/h——满载 12kg 约 5.2%/h，
     * 也就是重载时续航从 24 小时缩到 19 小时出头，"稍微多一点"而不是翻倍。
     * 待命静置 0.08%/h（2%/天）；回桩 100%/h（1 小时充满）。
     * 跑得远自然跑得久：段长 60/15/15/45 米 + 每层楼 6 米等效，里程与耗电同源。
     * 三个速率和载重系数都在 application.yml 的 cs-platform 下可调（robot-battery-*）。
     */
    private double perTick(double perMinute) {
        return perMinute * intervalMs / 60_000.0;
    }

    private double ratePerHour(boolean idle) {
        if (idle) {
            return props.getRobotBatteryIdleDrainPerHour();
        }
        return props.getRobotBatteryDrainPerHour()
                + props.getRobotBatteryLoadFactorPerKg() * loadKg;
    }

    private void drain() {
        if ("CHARGING".equals(taskState)) {
            return;
        }
        boolean idle = "IDLE".equals(taskState) || "PAUSED".equals(taskState);
        battery = Math.max(0, battery - perTick(ratePerHour(idle) / 60.0));

        if (battery < 20) {
            publishEvent("BATTERY_LOW", String.format("剩余电量 %.0f%%，自动返航充电", battery), 2);
            taskState = "CHARGING";
            loadKg = 0;
            node = 0;
            route = routeOf(6);
        }
    }

    // ================= 时序 =================

    /** 段时长按段长推：1 m/s 巡航，±10% 抖动（人挡、拐弯、减速带）。传入的是当前所在节点。 */
    private long hopMs(int currentNode) {
        int leg = Math.max(0, Math.min(currentNode, LEG_METERS.length - 1));
        return (long) (LEG_METERS[leg] / SPEED_MPS * 1000 * (0.9 + rnd.nextDouble() * 0.2));
    }

    private long idleMs() {
        return 120_000 + rnd.nextInt(181) * 1000L;
    }

    /** 梯口排队：大部分一两分钟内，交班/换药高峰能压到三五分钟。 */
    private long elevatorQueueMs() {
        int r = rnd.nextInt(100);
        if (r < 60) {
            return 10_000 + rnd.nextInt(36) * 1000L;
        }
        if (r < 90) {
            return 60_000 + rnd.nextInt(61) * 1000L;
        }
        return 180_000 + rnd.nextInt(121) * 1000L;
    }

    /** 乘梯本身：B1 到 12F 十三层，20 秒启停 + 每层 8 秒 ≈ 2 分 4 秒。 */
    private long elevatorRideMs() {
        long floors = destFloor - BASE_FLOOR;
        return (ELEVATOR_BASE_SEC + ELEVATOR_SEC_PER_FLOOR * floors) * 1000L;
    }

    private String signerOf(int floor) {
        return SIGNERS[rnd.nextInt(SIGNERS.length)].replace("12F", floor + "F");
    }

    private static String duration(long sec) {
        long m = sec / 60;
        long s = sec % 60;
        return m > 0 ? m + " 分 " + s + " 秒" : s + " 秒";
    }

    private void publishTick() {
        updateState(battery < 20 ? "ALARM" : ("IDLE".equals(taskState) ? "IDLE" : "RUNNING"));

        Map<String, Object> values = new LinkedHashMap<>();
        values.put("state", taskState);
        values.put("location", route[Math.max(0, Math.min(node, route.length - 1))]);
        values.put("battery", (int) Math.round(battery));
        values.put("loadKg", loadKg);
        values.put("odometerM", odometer);
        publishTelemetry(values, battery < 20 ? "BATTERY_LOW" : null, battery < 20 ? 2 : null);
    }

    // ================= 指令 =================

    @Override
    protected void onCommand(JsonNode payload) {
        String cmd = payload.path("cmd").asText("");
        long now = System.currentTimeMillis();
        switch (cmd) {
            case "PAUSE" -> {
                taskState = "PAUSED";
                publishStatus("PAUSED");
                publishAck(payload.path("requestId").asText(null), true, "已暂停");
            }
            case "RESUME" -> {
                taskState = node >= route.length - 1 ? "RETURNING" : "DELIVERING";
                nextHopAt = now + hopMs(node);
                publishStatus("RUNNING");
                publishAck(payload.path("requestId").asText(null), true, "继续配送");
            }
            case "GO_HOME" -> {
                taskState = "RETURNING";
                nextHopAt = now + hopMs(node);
                publishAck(payload.path("requestId").asText(null), true, "返回出发点");
            }
            default -> publishAck(payload.path("requestId").asText(null), false, "不支持该指令");
        }
    }
}
