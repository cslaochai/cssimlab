package com.cs.simlab.device.device;

import com.cs.simlab.device.config.DevicePlatformProperties;
import com.fasterxml.jackson.databind.JsonNode;
import org.eclipse.paho.client.mqttv3.MqttException;

import java.time.LocalDate;
import java.time.LocalTime;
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
 * 载重按"箱"算，不按"单"直接赋值：药房取货是一箱一箱扫码装车的（每箱 6~9 秒），
 * 到护士站也是逐箱核对签收（每箱 4~6 秒）。所以车上的载重是从 0 阶梯涨到本单总重，
 * 途中恒定，卸货时再阶梯落回 0——绝不会出现"上一秒 0、下一秒 10 公斤"的跳变。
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

    /** 装货节拍：药房每取一箱要扫码、核对、放入对应仓位，约 6~9 秒；最后一箱装完关门落锁 3 秒。 */
    private static final long LOAD_STEP_MS = 7_000;
    private static final long LOAD_SETTLE_MS = 3_000;
    /** 签收节拍：护士逐箱核对品名数量并签字，每箱 4~6 秒。 */
    private static final long SIGN_STEP_MS = 5_000;

    /** 电梯：开关门+启停 20 秒，每过一层 8 秒；排队另外算。 */
    private static final long ELEVATOR_BASE_SEC = 20;
    private static final long ELEVATOR_SEC_PER_FLOOR = 8;
    /** 每层楼按 6 米"等效水平距离"计入里程与耗电。 */
    private static final double METERS_PER_FLOOR = 6;

    /** 单箱重量区间（kg）：封闭药箱、无菌器械包每箱都在 2.4~3.6kg 之间，一单 1~4 箱。 */
    private static final double BOX_KG_MIN = 2.4;
    private static final double BOX_KG_MAX = 3.6;
    private static final int BOX_COUNT_MAX = 4;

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

    /** 车上货物重量：只反映"此刻真正在车上的货"，装一箱涨一箱，卸一箱落一箱。 */
    private double loadKg;
    /** 本单货物总重（装齐后的重量）。 */
    private double tripLoadKg;
    /** 单箱基准重量。 */
    private double boxKg;
    /** 本单箱数、当前在车上的箱数。 */
    private int boxCount;
    private int boxesOnboard;
    /** 下一箱装/卸的到点时间。 */
    private long boxClock;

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
    /** 暂停前的阶段，恢复时原地续跑。 */
    private String resumeState;

    public DeliveryRobot(DevicePlatformProperties props, ScheduledExecutorService scheduler, String id,
                         String homeArea, long intervalMs) throws MqttException {
        super(props, scheduler, "robot", id, intervalMs);
        this.homeArea = homeArea;
        this.node = 0;
        this.route = routeOf(6);
        this.stageDeadline = System.currentTimeMillis() + 8_000;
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
                // 逐箱装车：每 6~9 秒落一箱，载重阶梯上升
                if (now >= boxClock) {
                    boxesOnboard = Math.min(boxCount, boxesOnboard + 1);
                    loadKg = onboardKg();
                    boxClock = now + stepJitter(LOAD_STEP_MS, 3_000);
                    if (boxesOnboard >= boxCount) {
                        publishEvent("CARGO_LOADED", String.format(
                                "任务单 %s 装车完成｜%d 箱 %s｜载重 %.1fkg｜关门落锁，准备发车",
                                orderNo, boxCount, goods.type(), loadKg), 1);
                        taskState = "DELIVERING";
                        node = 0;
                        nextHopAt = now + LOAD_SETTLE_MS + hopMs(0);
                    }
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
                    // 到站：逐箱核对签收，载重阶梯回落
                    taskState = "SIGNING";
                    boxClock = now + stepJitter(SIGN_STEP_MS, 2_000);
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
                if (now >= boxClock) {
                    boxesOnboard = Math.max(0, boxesOnboard - 1);
                    loadKg = onboardKg();
                    boxClock = now + stepJitter(SIGN_STEP_MS, 2_000);
                    if (boxesOnboard == 0) {
                        finishTask(now);
                    }
                }
            }
            case "PAUSED" -> {
                // 暂停就是暂停：不推进任务，也不顺手开新单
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
                        boxesOnboard = 0;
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

    /** 车上货物重量：0 箱为 0；装满为本单总重；中途按单箱基准重量折算。 */
    private double onboardKg() {
        if (boxesOnboard <= 0) {
            return 0;
        }
        if (boxesOnboard >= boxCount) {
            return round1(tripLoadKg);
        }
        return round1(boxKg * boxesOnboard);
    }

    // ================= 任务单 =================

    private void startTask(long now) {
        goods = GOODS[rnd.nextInt(GOODS.length)];
        destFloor = DEST_FLOORS[rnd.nextInt(DEST_FLOORS.length)];
        route = routeOf(destFloor);
        orderNo = "T" + LocalDate.now().format(DAY) + "-" + String.format("%03d", ++taskSeq);
        boxNo = "BX-" + orderNo.substring(1);
        signer = signerOf(destFloor);

        // 一单拆成 1~4 箱，按单箱 2.4~3.6kg 折算箱数；总重不变，只是"装车过程"更真实
        tripLoadKg = round1(rnd.nextDouble(goods.kgMin(), goods.kgMax()));
        boxKg = round1(BOX_KG_MIN + rnd.nextDouble() * (BOX_KG_MAX - BOX_KG_MIN));
        boxCount = Math.min(BOX_COUNT_MAX, Math.max(1, (int) Math.ceil(tripLoadKg / boxKg)));
        boxKg = round1(tripLoadKg / boxCount);
        boxesOnboard = 0;
        loadKg = 0;

        taskStartAt = now;
        odometerAtStart = odometer;
        elevatorWaitedMs = 0;
        node = 0;
        taskState = "LOADING";
        boxClock = now + stepJitter(LOAD_STEP_MS, 3_000);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("orderNo", orderNo);
        data.put("goodsType", goods.type());
        data.put("goods", goods.item());
        data.put("from", BASE_LABEL + " " + goods.from());
        data.put("to", destFloor + "F 护士站");
        data.put("boxNo", boxNo);
        data.put("boxCount", boxCount);
        data.put("dispatcher", goods.dispatcher());
        data.put("signer", signer);
        data.put("loadKg", tripLoadKg);
        data.put("route", String.join(" → ", route));

        publishEvent("TASK_START", String.format(
                "任务单 %s 已生成｜%s %s → %dF 护士站｜%s %s｜%d 箱 药箱 %s｜下单人 %s｜本单货物 %.1fkg｜待签收 %s｜药房开始装车",
                orderNo, BASE_LABEL, goods.from(), destFloor, goods.type(), goods.item(), boxCount,
                boxNo, goods.dispatcher(), tripLoadKg, signer), 1, data);
    }

    private void finishTask(long now) {
        long totalSec = Math.max(1, (now - taskStartAt) / 1000);
        double meters = round1(odometer - odometerAtStart);
        taskState = "RETURNING";
        node = route.length - 1;
        nextHopAt = now + hopMs(node);
        loadKg = 0;
        boxesOnboard = 0;

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("orderNo", orderNo);
        data.put("signer", signer);
        data.put("boxNo", boxNo);
        data.put("boxCount", boxCount);
        data.put("totalSec", totalSec);
        data.put("elevatorSec", elevatorWaitedMs / 1000);
        data.put("queueSec", elevatorQueueMs / 1000);
        data.put("rideSec", elevatorRideMs / 1000);
        data.put("odometerM", meters);

        publishEvent("TASK_COMPLETE", String.format(
                "任务单 %s 已签收｜签收人 %s｜%d 箱逐箱核对完毕｜全程 %s（其中乘梯 %s：排队 %d 秒 + 运行 %d 秒）｜里程 %.0f 米",
                orderNo, signer, boxCount, duration(totalSec), duration(elevatorWaitedMs / 1000),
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
            if (boxesOnboard > 0) {
                // 车上有货不能直接回桩：先就近卸到药房暂存，再回充
                publishEvent("CARGO_UNLOAD", String.format(
                        "任务单 %s 车上仍有 %d 箱 %.1fkg，已转交药房暂存后回桩", orderNo, boxesOnboard, loadKg), 2);
            }
            taskState = "CHARGING";
            loadKg = 0;
            boxesOnboard = 0;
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

    /** 装/卸一箱的节拍：基准 + 0~jitter 秒的随机（找仓位、扫码慢、护士正在接电话）。 */
    private long stepJitter(long baseMs, long jitterMs) {
        return baseMs + (long) (rnd.nextDouble() * jitterMs);
    }

    /**
     * 任务间隔：不是"跑完立刻接下一单"，真实调度是按病区补药节奏来的。
     * <p>
     * 白天发药高峰（7:30~11:30、13:30~17:30）两趟之间 8~16 分钟；
     * 平峰（11:30~13:30、17:30~21:00）12~25 分钟；
     * 夜里（21:00~7:30）只有急送和标本，30~60 分钟一趟。
     * 单台车白天每小时约 2~3 单，两台车一天 60~80 单——和一家 12 层病区的实际量对得上。
     */
    private long idleMs() {
        int hour = LocalTime.now().getHour();
        int minute = LocalTime.now().getMinute();
        int hm = hour * 60 + minute;

        boolean peak = (hm >= 450 && hm < 690) || (hm >= 810 && hm < 1050);   // 7:30-11:30 / 13:30-17:30
        boolean night = hm >= 1260 || hm < 450;                                // 21:00-7:30
        if (night) {
            return minutes(30, 60);
        }
        if (peak) {
            return minutes(8, 16);
        }
        return minutes(12, 25);
    }

    private long minutes(int min, int max) {
        return (min + rnd.nextInt(max - min + 1)) * 60_000L;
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
        String uiState = battery < 20
                ? "ALARM"
                : switch (taskState) {
                    case "IDLE" -> "IDLE";
                    case "PAUSED" -> "PAUSED";
                    default -> "RUNNING";
                };
        updateState(uiState);

        Map<String, Object> values = new LinkedHashMap<>();
        values.put("state", taskState);
        values.put("location", route[Math.max(0, Math.min(node, route.length - 1))]);
        values.put("battery", (int) Math.round(battery));
        // 载重是"此刻车上的货"，装一箱涨、卸一箱落；IDLE / 充电 / 返程恒为 0
        values.put("loadKg", loadKg);
        values.put("tripLoadKg", tripLoadKg);
        values.put("boxCount", boxCount);
        values.put("boxesOnboard", boxesOnboard);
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
                // 记住暂停在哪个阶段，恢复时原地接着跑（装货装一半就接着装，签收签一半就接着签）
                resumeState = taskState;
                taskState = "PAUSED";
                publishStatus("PAUSED");
                publishAck(payload.path("requestId").asText(null), true, "已暂停");
            }
            case "RESUME" -> {
                String back = (resumeState == null || "PAUSED".equals(resumeState) || "IDLE".equals(resumeState))
                        ? (node >= route.length - 1 ? "RETURNING" : "DELIVERING")
                        : resumeState;
                taskState = back;
                switch (back) {
                    case "LOADING" -> boxClock = now + stepJitter(LOAD_STEP_MS, 3_000);
                    case "SIGNING" -> boxClock = now + stepJitter(SIGN_STEP_MS, 2_000);
                    case "WAITING_ELEVATOR" -> stageDeadline = now + elevatorQueueMs + elevatorRideMs;
                    default -> nextHopAt = now + hopMs(node);
                }
                resumeState = null;
                publishStatus("RUNNING");
                publishAck(payload.path("requestId").asText(null), true, "继续配送");
            }
            case "GO_HOME" -> {
                if (boxesOnboard > 0) {
                    publishAck(payload.path("requestId").asText(null), false,
                            "车上有 " + boxesOnboard + " 箱货物，需先完成签收才能回桩");
                    return;
                }
                taskState = "RETURNING";
                nextHopAt = now + hopMs(node);
                publishAck(payload.path("requestId").asText(null), true, "返回出发点");
            }
            default -> publishAck(payload.path("requestId").asText(null), false, "不支持该指令");
        }
    }
}
