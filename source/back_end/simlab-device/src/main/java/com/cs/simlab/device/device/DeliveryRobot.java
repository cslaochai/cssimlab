package com.cs.simlab.device.device;

import com.cs.simlab.device.config.DevicePlatformProperties;
import com.fasterxml.jackson.databind.JsonNode;
import org.eclipse.paho.client.mqttv3.MqttException;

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

    /**
     * 起点楼层：HIS 站点名自带楼层前缀（「1F 检验科标本接收窗」「B1 药房」），解析不出按一层。
     * <p>
     * 以前写死「B1 药房」：单据是从 1F 检验科/洗涤中心/静配中心取货，车上却显示在 B1 装药，
     * 乘梯时长也按 B1 到病区算，看板上的位置与里程全对不上真实站点。
     */
    private static final int DEFAULT_FLOOR = 1;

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
     * 任务品类：只承载 HIS 下行单据里的品类/品名/取货点/下单人，仿真器不再自产货单。
     */
    private record Goods(String type, String item, String from, String dispatcher, double kgMin, double kgMax) {
    }

    private static final String[] SIGNERS = {"12F 护士站 王丽", "12F 护士站 陈曦", "12F 护士站 刘芳"};

    private final String homeArea;
    /** 充电桩楼层与站名：取 HIS 台账 location（「1F 住院药房充电桩」→ 1F / 住院药房）。 */
    private final int homeFloor;
    private final String homeStation;
    private int node;
    private double battery = 85;
    /** 本次充电开始时刻，用于"充了多久"的事件文案与退出条件。 */
    private long chargeStartAt;
    /** BATTERY_LOW 只报一次：不加这个标记会在每个 tick 都发一条，告警列表被同一台车刷屏。 */
    private boolean lowBatteryReported;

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
    private String orderNo;
    private Goods goods;
    private String boxNo;
    private String signer;
    private int destFloor;
    /** 本单取货楼层与收货站名：路线、乘梯时长、里程都按这张单自己的起止点算。 */
    private int fromFloor = DEFAULT_FLOOR;
    private String toStationLabel;
    private String priority;
    private String[] route;
    private long taskStartAt;
    private double odometerAtStart;
    private long elevatorWaitedMs;
    private long elevatorQueueMs;
    private long elevatorRideMs;

    /** HIS 调度下行、尚未开始执行的任务单；忙碌时先挂单，回到 IDLE 再接。 */
    private JsonNode pendingOrder;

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
        this.homeFloor = floorOf(homeArea);
        this.homeStation = stationOf(homeArea);
        this.node = 0;
        // 待命只有一条腿：停在桩上，哪也不去
        this.route = new String[]{homeLabel()};
        // 上电电量按设备号固定分配（76~92），不要用随机数：
        // 每次重启都随机的话，看板上同一台车的电量会平白跳上去，看起来像"自己充了电"又没充电记录
        this.battery = 76 + Math.floorMod(id.hashCode(), 17);
        declarePower("battery_dock", "电池·回桩充电");
    }

    /** 充电桩位置：楼层前缀 + 站名，如「1F 住院药房」。 */
    private String homeLabel() {
        return floorLabel(homeFloor, homeStation);
    }

    /** 配送路线：取货点 → 电梯厅 → 轿厢 → 目标楼层走廊 → 收货护士站。 */
    private static String[] routeOf(int fromFloor, String fromStation, int toFloor, String toStation) {
        return new String[]{floorLabel(fromFloor, fromStation), floorLabel(fromFloor, "电梯厅"),
                "1 号电梯", floorLabel(toFloor, "走廊"), floorLabel(toFloor, toStation)};
    }

    /** 楼层标签：-1 记 B1，1 记 1F；文本已经带了前缀就不重复加。 */
    private static String floorLabel(int floor, String text) {
        String prefix = floor < 0 ? "B" + Math.abs(floor) : floor + "F";
        if (text == null || text.isBlank()) {
            return prefix;
        }
        String body = text.trim();
        return body.startsWith(prefix) ? body : prefix + " " + body;
    }

    /** 站点名解析楼层：「1F 检验科标本接收窗」→ 1，「B1 药房」→ -1，认不出按一层。 */
    private static int floorOf(String label) {
        if (label == null || label.isBlank()) {
            return DEFAULT_FLOOR;
        }
        String s = label.trim();
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?i)(?:^|\\s)([Bb])?(\\d{1,2})\\s*F").matcher(s);
        if (m.find()) {
            int n = Integer.parseInt(m.group(2));
            return m.group(1) == null ? n : -n;
        }
        // 有些站点名只写「B1 药房」，楼层后缀 F 省略
        java.util.regex.Matcher basement = java.util.regex.Pattern
                .compile("(?i)^([Bb])(\\d{1,2})(?:\\s|$)").matcher(s);
        if (basement.find()) {
            return -Integer.parseInt(basement.group(2));
        }
        return DEFAULT_FLOOR;
    }

    /** 站点名去掉楼层前缀与"充电桩/待命点"尾巴：「1F 住院药房充电桩」→ 住院药房。 */
    private static String stationOf(String label) {
        if (label == null || label.isBlank()) {
            return "住院药房";
        }
        String s = label.trim()
                .replaceAll("^(?:[Bb])?\\d{1,2}F\\s*", "")
                .replaceAll("(充电桩|充电位|待命点|停靠点|充电站)$", "")
                .trim();
        return s.isBlank() ? "住院药房" : s;
    }

    @Override
    public String businessRefNo() {
        return orderNo == null || orderNo.isBlank() ? null : orderNo;
    }

    @Override
    public String locationLabel() {
        // 落库/事件带的"在哪"就是此刻所在节点：待命时是充电桩，配送中是这条腿的站点
        return route[Math.max(0, Math.min(node, route.length - 1))];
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
                // 只接 HIS 调度下行的任务单；没有派单时空闲待命，不再自产配送任务。
                // 待命不补电：真机车是"电量见底才回桩"，闲着就充电会让车队长期挂在桩上，派单没人接。
                if (pendingOrder != null) {
                    startExternalTask(pendingOrder, now);
                    pendingOrder = null;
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
                    // 梯口排队 + 乘梯：从取货楼层到病区，光坐梯就要一两分钟，被占着还得再等
                    elevatorQueueMs = elevatorQueueMs();
                    elevatorRideMs = elevatorRideMs();
                    elevatorStartAt = now;
                    stageDeadline = now + elevatorQueueMs + elevatorRideMs;
                    taskState = "WAITING_ELEVATOR";
                    Map<String, Object> extra = new LinkedHashMap<>();
                    extra.put("orderNo", orderNo);
                    extra.put("fromFloor", floorLabel(fromFloor, null));
                    extra.put("toFloor", destFloor + "F");
                    extra.put("queueSec", elevatorQueueMs / 1000);
                    extra.put("rideSec", elevatorRideMs / 1000);
                    extra.put("expectWaitSec", (elevatorQueueMs + elevatorRideMs) / 1000);
                    publishEvent("ELEVATOR_WAIT", String.format(
                            "任务单 %s：1 号电梯排队 %d 秒，乘梯 %s→%dF 约 %d 秒，本趟配送顺延 %d 秒",
                            orderNo, elevatorQueueMs / 1000, floorLabel(fromFloor, null), destFloor,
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
                    // 起点缺失时按本趟预计的等梯+乘梯时长记账，绝不拿 now 直接减 0
                    elevatorWaitedMs += elevatorStartAt > 0
                            ? now - elevatorStartAt
                            : elevatorQueueMs + elevatorRideMs;
                    node = Math.min(node + 1, route.length - 1);
                    // 出梯这一跳要把垂直里程（每层 6 米）和"梯厅→走廊"那段一起记上
                    advance(METERS_PER_FLOOR * Math.abs(destFloor - fromFloor) + LEG_METERS[2]);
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
                        // 一趟结束，车是空的、也没单：本单相关字段全部归零，别把上一单的 9.0kg 带到待命里
                        loadKg = 0;
                        boxesOnboard = 0;
                        boxCount = 0;
                        tripLoadKg = 0;
                        // 回桩：位置回到自己的充电桩，路线收回成一条腿
                        route = new String[]{homeLabel()};
                    }
                }
            }
            case "CHARGING" -> {
                battery = Math.min(100, battery + perTick(props.getRobotBatteryChargePerHour() / 60.0));
                // 双阈值：充到离桩线就走，不等充满。有单在等就立刻发车，没单就转 IDLE 待命，
                // 把桩位让给还在补能的车——否则整队车会挂到 95% 才下来，调度这段时间一台都派不出去。
                if (battery >= props.getRobotBatteryReleasePct()) {
                    long mins = chargeStartAt > 0 ? Math.max(1, (now - chargeStartAt) / 60_000) : 0;
                    double at = battery;
                    chargeStartAt = 0;
                    if (pendingOrder != null) {
                        JsonNode order = pendingOrder;
                        pendingOrder = null;
                        publishEvent("CHARGE_RELEASE", String.format(
                                "在桩接单：充到 %.0f%%（%d 分钟）直接发车", at, mins), 1);
                        startExternalTask(order, now);
                    } else {
                        taskState = "IDLE";
                        publishEvent("CHARGE_RELEASE", String.format(
                                "已充到离桩线 %.0f%%（%d 分钟），离桩待命接单", at, mins), 1);
                    }
                }
            }
            default -> taskState = "IDLE";
        }

        drain(now);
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

    /** 接 HIS 调度下行的任务单：货物、路线、签收人、优先级全部以单据为准。 */
    private void startExternalTask(JsonNode payload, long now) {
        String no = text(payload, "orderNo");
        String goodsType = text(payload, "goodsType");
        String goodsName = text(payload, "goodsName");
        String fromStation = text(payload, "fromStation");
        String toStation = text(payload, "toStation");
        int floor = payload.path("toFloor").asInt(6);
        double tripKg = payload.path("loadKg").asDouble(0);
        int boxes = payload.path("boxCount").asInt(1);
        String requester = text(payload, "requesterName");
        String prio = priorityLabel(payload.path("priority").asInt(1));
        Goods picked = new Goods(goodsType, goodsName, fromStation, requester, tripKg, tripKg);
        String signer = text(payload, "signer");
        if (signer == null || signer.isBlank()) {
            signer = signerOf(floor);
        }
        beginTask(now, no, picked, floor, signer, prio, tripKg, Math.max(1, boxes),
                fromStation, toStation, requester);
    }

    private void beginTask(long now, String orderNo, Goods picked, int floor, String signer,
                           String priority, double tripKg, int boxes, String fromStation,
                           String toStation, String dispatcher) {
        this.goods = picked;
        this.destFloor = floor;
        // 起点楼层与站名一律按 HIS 单据：单据从 1F 检验科/洗涤中心/静配中心取货，就从那一层装车，
        // 不能所有单都从 B1 药房出发——那样位置、乘梯时长、里程全对不上实际站点
        this.fromFloor = floorOf(fromStation);
        this.toStationLabel = stationOf(toStation);
        this.route = routeOf(fromFloor, stationOf(fromStation), floor, toStationLabel);
        this.orderNo = orderNo;
        this.boxNo = "BX-" + orderNo.replaceAll("^[A-Z]+", "");
        this.signer = signer;
        this.priority = priority;

        this.tripLoadKg = round1(tripKg);
        this.boxKg = round1(BOX_KG_MIN + rnd.nextDouble() * (BOX_KG_MAX - BOX_KG_MIN));
        this.boxCount = Math.min(BOX_COUNT_MAX, Math.max(1, boxes));
        this.boxKg = round1(this.tripLoadKg / this.boxCount);
        this.boxesOnboard = 0;
        this.loadKg = 0;

        this.taskStartAt = now;
        this.odometerAtStart = odometer;
        this.elevatorWaitedMs = 0;
        this.node = 0;
        this.taskState = "LOADING";
        this.boxClock = now + stepJitter(LOAD_STEP_MS, 3_000);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("orderNo", orderNo);
        data.put("goodsType", picked.type());
        data.put("goods", picked.item());
        data.put("from", fromStation);
        data.put("to", toStation);
        data.put("boxNo", boxNo);
        data.put("boxCount", boxCount);
        data.put("dispatcher", dispatcher);
        data.put("signer", signer);
        data.put("loadKg", tripLoadKg);
        data.put("priority", priority);
        data.put("route", String.join(" → ", route));

        publishEvent("TASK_START", String.format(
                "任务单 %s 已接单｜%s｜%s → %s｜%s %s｜%d 箱 药箱 %s｜下单人 %s｜本单货物 %.1fkg｜待签收 %s｜开始装车",
                orderNo, priority, fromStation, toStation, picked.type(), picked.item(), boxCount,
                boxNo, dispatcher, tripLoadKg, signer), 1, data);
    }

    private void finishTask(long now) {
        long totalSec = Math.max(1, (now - taskStartAt) / 1000);
        double meters = round1(odometer - odometerAtStart);
        taskState = "RETURNING";
        // 返程路线：签收的护士站原路下楼，回自己那台充电桩待命（不是回取货站点）
        this.route = routeOf(destFloor, toStationLabel, homeFloor, homeStation);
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

    // ================= 状态持久化（重启续跑） =================

    @Override
    public String phase() {
        return taskState;
    }

    /**
     * 导出续跑检查点：车次单据、当前节点、在车箱数与载重、四个阶段时钟、待接任务。
     * 里程和电量一起带上——重启不能把今天跑过的里程和掉过的电"归零重来"。
     */
    @Override
    public Map<String, Object> checkpoint() {
        Map<String, Object> cp = new LinkedHashMap<>(super.checkpoint());
        cp.put("phase", taskState);
        cp.put("node", node);
        cp.put("battery", round1(battery));
        cp.put("odometer", odometer);
        cp.put("route", String.join("|", route));
        cp.put("orderNo", orderNo);
        cp.put("goodsType", goods == null ? null : goods.type());
        cp.put("goodsItem", goods == null ? null : goods.item());
        cp.put("goodsFrom", goods == null ? null : goods.from());
        cp.put("goodsDispatcher", goods == null ? null : goods.dispatcher());
        cp.put("boxNo", boxNo);
        cp.put("signer", signer);
        cp.put("destFloor", destFloor);
        cp.put("fromFloor", fromFloor);
        cp.put("toStationLabel", toStationLabel);
        cp.put("priority", priority);
        cp.put("boxCount", boxCount);
        cp.put("boxesOnboard", boxesOnboard);
        cp.put("loadKg", loadKg);
        cp.put("tripLoadKg", tripLoadKg);
        cp.put("boxKg", boxKg);
        cp.put("taskStartAt", taskStartAt);
        cp.put("odometerAtStart", odometerAtStart);
        cp.put("elevatorWaitedMs", elevatorWaitedMs);
        cp.put("elevatorQueueMs", elevatorQueueMs);
        cp.put("elevatorRideMs", elevatorRideMs);
        // 乘梯起点也要落检查点：只在内存里存，重启后回到 0，出梯时 now-0 会算出上亿分钟的等梯时长
        cp.put("elevatorStartAt", elevatorStartAt);
        cp.put("stageDeadline", stageDeadline);
        cp.put("nextHopAt", nextHopAt);
        cp.put("boxClock", boxClock);
        cp.put("chargeStartAt", chargeStartAt);
        cp.put("lowBatteryReported", lowBatteryReported);
        if (pendingOrder != null) {
            cp.put("pendingOrder", pendingOrder.toString());
        }
        return cp;
    }

    /**
     * 按检查点续跑：装货装到一半接着装、在梯厅排队接着等、签收签一半接着签。
     * <p>
     * 物理量（电量、里程）无论是否续跑任务都先回填——重启不能把今天掉过的电、跑过的里程归零重来；
     * 只有在途任务的单据/节点/载重随阶段恢复，待命/在桩的车不带上一趟的任务尾巴。
     */
    @Override
    public boolean restoreCheckpoint(Map<String, Object> cp) {
        if (cp == null || cp.isEmpty()) {
            return false;
        }
        try {
            String phase = str(cp.get("phase"));
            long now = System.currentTimeMillis();

            // 物理量先回填：电量、里程不随任务态一起重置。
            this.odometer = dbl(cp.get("odometer"), 0);
            Object bat = cp.get("battery");
            if (bat instanceof Number n) {
                this.battery = n.doubleValue();
            }
            this.chargeStartAt = longOf(cp.get("chargeStartAt"), 0);
            this.lowBatteryReported = cpBool(cp, "lowBatteryReported", false);

            // 待命/在桩不续跑上一趟的任务尾巴：清空在途货物与挂单，按待命上线；电量里程已恢复。
            if (phase == null || "IDLE".equals(phase) || "CHARGING".equals(phase)) {
                this.taskState = "CHARGING".equals(phase) ? "CHARGING" : "IDLE";
                this.loadKg = 0;
                this.boxesOnboard = 0;
                this.boxCount = 0;
                this.tripLoadKg = 0;
                this.pendingOrder = null;
                return false;
            }

            this.taskState = phase;
            this.node = intOf(cp.get("node"), 0);
            String routeText = str(cp.get("route"));
            if (routeText != null && !routeText.isBlank()) {
                this.route = routeText.split("\\|");
            }
            this.orderNo = str(cp.get("orderNo"));
            String goodsType = str(cp.get("goodsType"));
            if (goodsType != null) {
                this.goods = new Goods(goodsType, str(cp.get("goodsItem")), str(cp.get("goodsFrom")),
                        str(cp.get("goodsDispatcher")), 0, 0);
            }
            this.boxNo = str(cp.get("boxNo"));
            this.signer = str(cp.get("signer"));
            this.destFloor = intOf(cp.get("destFloor"), 6);
            // 老检查点没有起点楼层：按路线里的电梯厅那一条腿反推，推不出按默认一层
            this.fromFloor = intOf(cp.get("fromFloor"), floorOf(route.length > 1 ? route[1] : null));
            this.toStationLabel = str(cp.get("toStationLabel"));
            this.priority = str(cp.get("priority"));
            this.boxCount = intOf(cp.get("boxCount"), 1);
            this.boxesOnboard = intOf(cp.get("boxesOnboard"), 0);
            this.tripLoadKg = dbl(cp.get("tripLoadKg"), 0);
            this.loadKg = dbl(cp.get("loadKg"), 0);
            this.boxKg = dbl(cp.get("boxKg"), 0);
            this.taskStartAt = longOf(cp.get("taskStartAt"), now);
            this.odometerAtStart = dbl(cp.get("odometerAtStart"), 0);
            this.elevatorWaitedMs = longOf(cp.get("elevatorWaitedMs"), 0);
            this.elevatorQueueMs = longOf(cp.get("elevatorQueueMs"), 0);
            this.elevatorRideMs = longOf(cp.get("elevatorRideMs"), 0);
            // 老检查点没有这一项：按"刚进梯口"处理，别让出梯时把 now-0 记成上亿分钟
            this.elevatorStartAt = Math.max(longOf(cp.get("elevatorStartAt"), now), now);
            // 截止时间已经过去的，钉到"现在"——step() 会立刻推进到下一阶段，不会一口气跳完几跳
            this.stageDeadline = Math.max(longOf(cp.get("stageDeadline"), now), now);
            this.nextHopAt = Math.max(longOf(cp.get("nextHopAt"), now), now);
            this.boxClock = Math.max(longOf(cp.get("boxClock"), now), now);
            String pending = str(cp.get("pendingOrder"));
            if (pending != null && !pending.isBlank()) {
                this.pendingOrder = json.readTree(pending);
            }
            publishStatus("RUNNING");
            publishEvent("TASK_RESUME", String.format(
                    "进程重启，任务单 %s 从 %s 续跑｜节点 %s｜在车 %d/%d 箱 %.1fkg｜电量 %.0f%%",
                    orderNo, taskState, route[Math.max(0, Math.min(node, route.length - 1))],
                    boxesOnboard, boxCount, loadKg, battery), 1);
            return true;
        } catch (Exception e) {
            log.warn("{} 检查点恢复失败，按初始态上线", id, e);
            return false;
        }
    }

    private static String str(Object v) {
        return v == null ? null : String.valueOf(v);
    }

    private static int intOf(Object v, int def) {
        return v instanceof Number n ? n.intValue() : def;
    }

    private static long longOf(Object v, long def) {
        return v instanceof Number n ? n.longValue() : def;
    }

    private static double dbl(Object v, double def) {
        return v instanceof Number n ? n.doubleValue() : def;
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

    private void drain(long now) {
        if ("CHARGING".equals(taskState)) {
            return;
        }
        boolean idle = "IDLE".equals(taskState) || "PAUSED".equals(taskState);
        battery = Math.max(0, battery - perTick(ratePerHour(idle) / 60.0));

        if (battery >= 20) {
            lowBatteryReported = false;
        }
        if (battery < 20 && !lowBatteryReported) {
            lowBatteryReported = true;
            publishEvent("BATTERY_LOW", String.format("剩余电量 %.0f%%，自动返航充电", battery), 2);
            if (boxesOnboard > 0) {
                // 车上有货不能直接回桩：先就近卸到药房暂存，再回充
                publishEvent("CARGO_UNLOAD", String.format(
                        "任务单 %s 车上仍有 %d 箱 %.1fkg，已转交药房暂存后回桩", orderNo, boxesOnboard, loadKg), 2);
            }
            taskState = "CHARGING";
            // 记下回桩时刻：CHARGE_RELEASE 的"充了 X 分钟"靠它算，漏了就永远是 0 分钟
            chargeStartAt = now;
            loadKg = 0;
            boxesOnboard = 0;
            boxCount = 0;
            tripLoadKg = 0;
            node = 0;
            // 回桩补能：位置就是自己的充电桩
            route = new String[]{homeLabel()};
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

    /** 乘梯本身：20 秒启停 + 每层 8 秒，楼层差按本单起点到收货楼层算（1F→12F 十一次停靠约 1 分 48 秒）。 */
    private long elevatorRideMs() {
        long floors = Math.abs(destFloor - fromFloor);
        return (ELEVATOR_BASE_SEC + ELEVATOR_SEC_PER_FLOOR * floors) * 1000L;
    }

    private String signerOf(int floor) {
        return SIGNERS[rnd.nextInt(SIGNERS.length)].replace("12F", floor + "F");
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node == null ? null : node.path(field);
        return v == null || v.isMissingNode() || v.isNull() ? null : v.asText();
    }

    private static String priorityLabel(int code) {
        return switch (code) {
            case 3 -> "急送";
            case 2 -> "批量补货";
            default -> "常规";
        };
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
                    // 充电单独上报：全映射成 RUNNING 的话，看板上只能看到电量在涨、
                    // 却看不出这台车在桩上补电，调度也不该派单给它
                    case "CHARGING" -> "CHARGING";
                    default -> "RUNNING";
                };
        updateState(uiState);

        Map<String, Object> values = new LinkedHashMap<>();
        values.put("state", taskState);
        values.put("location", route[Math.max(0, Math.min(node, route.length - 1))]);
        values.put("battery", (int) Math.round(battery));
        // 优先级只属于这一单：空闲时没有任务，别把上一单的“急送”带进待命状态
        values.put("priority", "IDLE".equals(taskState) ? null : priority);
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
            case "ASSIGN_TASK" -> {
                JsonNode order = payload.path("payload");
                if (order.isMissingNode() || order.isNull()) {
                    order = payload;
                }
                // 充电中不能一句"已接收"了事：电量没到离桩线就如实拒单并给 ETA，
                // 否则 HIS 记成已派单、车还挂在桩上，单子会静默卡在"配送中"。
                if ("CHARGING".equals(taskState)) {
                    double release = props.getRobotBatteryReleasePct();
                    if (battery < release) {
                        long etaMin = Math.max(1, (long) Math.ceil((release - battery)
                                / (props.getRobotBatteryChargePerHour() / 60.0)));
                        publishAck(payload.path("requestId").asText(null), false, String.format(
                                "充电中 %.0f%%，未到离桩线 %.0f%%，约 %d 分钟可接单", battery, release, etaMin));
                        return;
                    }
                    // 已够电量：在桩直接接单，下一步 step() 会从 CHARGING 转去装车
                    pendingOrder = order;
                    publishAck(payload.path("requestId").asText(null), true, "在桩已到离桩线，任务已接收，立即发车");
                    return;
                }
                pendingOrder = order;
                boolean idle = "IDLE".equals(taskState);
                publishAck(payload.path("requestId").asText(null), idle,
                        idle ? "任务已接收，待发车" : "车辆忙碌中，任务排队等待");
            }
            case "CANCEL_TASK" -> {
                if ("DELIVERING".equals(taskState) || "SIGNING".equals(taskState)
                        || "WAITING_ELEVATOR".equals(taskState)) {
                    publishAck(payload.path("requestId").asText(null), false, "配送中，无法取消");
                    return;
                }
                pendingOrder = null;
                if ("LOADING".equals(taskState)) {
                    loadKg = 0;
                    boxesOnboard = 0;
                    boxCount = 0;
                    tripLoadKg = 0;
                    taskState = "IDLE";
                }
                publishAck(payload.path("requestId").asText(null), true, "任务已取消");
            }
            default -> publishAck(payload.path("requestId").asText(null), false, "不支持该指令");
        }
    }
}
