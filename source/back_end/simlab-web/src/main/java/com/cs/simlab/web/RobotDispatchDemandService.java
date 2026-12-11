package com.cs.simlab.web;

import com.cs.simlab.biz.auth.AuthClient;
import com.cs.simlab.biz.auth.Session;
import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.cs.simlab.persist.SimPersistService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.LongAdder;

/**
 * 物流机器人需求发生器：按节奏向 HIS 建配送单，由 HIS 调度选空闲车并 MQTT 下行。
 *
 * <p>真实医院的配送单来自各站点（静配/药房/检验/库房/CSSD/洗涤），不是机器人自己造的。
 * 设备层机器人只接 HIS 下行的 {@code ASSIGN_TASK}，本服务就是那个「下单的站点」：
 * 调 {@code POST /iot/robotDispatch/create}（autoAssign=true），HIS 落单、派车、下发，
 * 机器人接单执行，事件再回写单据。
 *
 * <p>24 小时常驻：夜间也有急送用药和急诊标本，只是量少、急送占比抬高；在途单到水位就停补，
 * 避免把待调度队列堆成山。
 */
@Component
public class RobotDispatchDemandService {

    private static final Logger log = LoggerFactory.getLogger(RobotDispatchDemandService.class);
    private static final DateTimeFormatter HHMM = DateTimeFormatter.ofPattern("HH:mm:ss");
    /** 水位满了只是「缓一拍」，10 秒后再看：积压不是错误，不该像异常分支一样睡 30 秒。 */
    private static final int BOARD_RETRY_SECONDS = 10;

    private final BizSimProperties props;
    private final SimPersistService persist;
    private JsonHttp http;
    private AuthClient auth;
    private Session session;

    private volatile boolean running;
    private volatile Thread scheduler;
    private volatile Instant startedAt;
    /** 上一次快照的在途单数（待调度+已派单+配送中），给看板看。 */
    private volatile int lastInFlight;
    /** 上一次快照的待调度单数：这一项才决定要不要继续造单。 */
    private volatile int lastPending;
    private volatile int lastFleetSize;
    private volatile String boardError = "";

    private final LongAdder created = new LongAdder();
    private final LongAdder failed = new LongAdder();
    private final LongAdder skippedBacklog = new LongAdder();

    private final List<Map<String, Object>> recent = new CopyOnWriteArrayList<>();
    private final List<Map<String, Object>> failures = new CopyOnWriteArrayList<>();

    /**
     * 发起人账号池：账号 → 会话，登录一次全程复用。
     *
     * <p>订单的 requester_id 取自 token，所以「我的配送单」按发起人收口——一个账号发全院，
     * 站点岗位打开浮窗就是几百张单。按池子随机挑人，每人的单量才像真实病区。
     */
    private final Map<String, Session> requesterSessions = new ConcurrentHashMap<>();
    /** 登录失败过的账号：不再逐单重试，免得每单一次登录风暴。 */
    private final Set<String> requesterDown = ConcurrentHashMap.newKeySet();

    public RobotDispatchDemandService(BizSimProperties props, SimPersistService persist) {
        this.props = props;
        this.persist = persist;
    }

    // ── 生命周期 ────────────────────────────────────────────

    public synchronized Map<String, Object> start(int minutes) {
        if (running) {
            return status();
        }
        ensureLogin();
        BizSimProperties.RobotDispatch cfg = props.getRobotDispatch();
        running = true;
        startedAt = Instant.now();
        scheduler = Thread.ofPlatform().name("robot-dispatch-scheduler").daemon(true).start(this::loop);
        log.info("机器人需求发生器启动：建单间隔 {}-{}s、线路 {} 条、积压水位 ×{}",
                cfg.getIntervalMinSeconds(), cfg.getIntervalMaxSeconds(),
                cfg.getTrips().size(), cfg.getBacklogRatio());
        return status();
    }

    public synchronized Map<String, Object> stop() {
        running = false;
        Thread s = scheduler;
        if (s != null) {
            s.interrupt();
        }
        log.info("机器人需求发生器停止补单（已下行的任务继续走完）");
        return status();
    }

    private void loop() {
        BizSimProperties.RobotDispatch cfg = props.getRobotDispatch();
        try {
            while (running) {
                try {
                    if (cfg.getTrips().isEmpty()) {
                        log.warn("机器人配送线路池为空，本轮不建单");
                        sleepSeconds(60);
                        continue;
                    }
                    // 水位只看「待调度」队列深度，执行中的单不算积压：
                    // 10 台车同时在跑是正常产能，不能因为它把造单停掉，否则跑完一波就断供。
                    Board board = loadBoard();
                    if (board != null && !board.hasRoom(cfg)) {
                        skippedBacklog.increment();
                        sleepSeconds(BOARD_RETRY_SECONDS);
                        continue;
                    }
                    createOrder(pickTrip(cfg));
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception e) {
                    failed.increment();
                    addFailure("-", "建单异常", e.getClass().getSimpleName() + ": " + e.getMessage());
                    log.warn("机器人需求发生器本轮异常：{}", e.getMessage());
                    sleepSeconds(30);
                }
                int min = Math.max(1, cfg.getIntervalMinSeconds());
                int max = Math.max(min, cfg.getIntervalMaxSeconds());
                sleepSeconds(ThreadLocalRandom.current().nextInt(min, max + 1));
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        log.info("机器人需求发生器调度器退出");
    }

    private BizSimProperties.RobotDispatch.Trip pickTrip(BizSimProperties.RobotDispatch cfg) {
        List<BizSimProperties.RobotDispatch.Trip> trips = cfg.getTrips();
        return trips.get(ThreadLocalRandom.current().nextInt(trips.size()));
    }

    /** 向 HIS 建一单并自动派车；HIS 选不到空闲车时单据留在待调度队列，不算造单失败。 */
    private void createOrder(BizSimProperties.RobotDispatch.Trip trip) {
        ensureLogin();
        BizSimProperties.RobotDispatch cfg = props.getRobotDispatch();
        Requester requester = pickRequester();

        int priority = trip.getPriority();
        if (isNight() && priority == 1 && ThreadLocalRandom.current().nextDouble() < cfg.getNightUrgentRatio()) {
            priority = 3;
        }

        // 站点用编码配，建单要的是站点 id（HIS 主键），所以先按 code 换 id
        Map<String, JsonNode> stations = stationsByCode();
        JsonNode apply = stations.get(trip.getApplyStationCode());
        JsonNode from = stations.get(trip.getFromStationCode());
        JsonNode to = stations.get(trip.getToStationCode());
        if (apply == null || from == null || to == null) {
            failed.increment();
            String missing = apply == null ? trip.getApplyStationCode()
                    : from == null ? trip.getFromStationCode() : trip.getToStationCode();
            addFailure(trip.getGoodsName(), "建单", "站点主数据缺编码 " + missing);
            log.warn("建单跳过：站点编码 {} 在 HIS /iot/robotStation/options 里找不到", missing);
            return;
        }
        String applyName = apply.path("stationName").asText("");
        String fromName = from.path("stationName").asText("");
        String toName = to.path("stationName").asText("");

        ObjectNode body = http.mapper().createObjectNode();
        body.put("applyStationId", apply.path("id").asText(""));
        body.put("fromStationId", from.path("id").asText(""));
        body.put("toStationId", to.path("id").asText(""));
        body.put("goodsType", trip.getGoodsType());
        body.put("goodsName", trip.getGoodsName());
        body.put("priority", priority);
        body.put("boxCount", trip.getBoxCount());
        body.put("autoAssign", true);
        body.put("remark", "仿真需求发生器：" + applyName + " 发起配送");

        CallResult r = postWithRelogin("/iot/robotDispatch/create", body.toString(), requester.session());
        if (!r.transportOk() || r.bizCode() != 200) {
            failed.increment();
            addFailure(trip.getGoodsName(), "建单", r.bizCode() + " " + r.message());
            log.warn("建单失败：{} → {}｜code={} {}", fromName, toName, r.bizCode(), r.message());
            return;
        }
        created.increment();
        String orderNo = "";
        double loadKg = 0;
        if (r.data() != null) {
            orderNo = r.data().path("orderNo").asText("");
            loadKg = r.data().path("loadKg").asDouble(0);
            if (orderNo.isBlank() && r.data().isTextual()) {
                orderNo = r.data().asText("");
            }
        }
        persistOrder(trip, priority, loadKg, orderNo, r, applyName, fromName, toName, requester.username());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("at", HHMM.format(LocalTime.now()));
        m.put("requester", requester.username());
        m.put("source", applyName);
        m.put("goodsType", trip.getGoodsType());
        m.put("goodsName", trip.getGoodsName());
        m.put("from", fromName);
        m.put("to", toName);
        m.put("priority", priorityLabel(priority));
        m.put("boxCount", trip.getBoxCount());
        // 总重由 HIS 按「品类 × 箱数」算好返回，仿真侧不重复维护单箱重量
        m.put("loadKg", loadKg);
        if (!orderNo.isBlank()) {
            m.put("orderNo", orderNo);
        }
        recent.add(0, m);
        while (recent.size() > 40) {
            recent.remove(recent.size() - 1);
        }
    }

    // ── 发起人账号池 ────────────────────────────────────────

    /** 一次建单用的身份：账号名给人看，会话给请求用。 */
    private record Requester(String username, Session session) {
    }

    /**
     * 随机挑一个发起人身份建单。
     *
     * <p>订单的 requester_id 取自 token，一个账号发全院会让那个账号的「我的配送单」堆几百张、
     * 别人的浮窗却是空的。池子为空或全部登录失败时退回主账号，流量不为一个账号的口令问题停摆。
     */
    private Requester pickRequester() {
        List<String> pool = props.getRobotDispatch().getRequesters();
        List<String> alive = new ArrayList<>();
        if (pool != null) {
            for (String u : pool) {
                if (u != null && !u.isBlank() && !requesterDown.contains(u)) {
                    alive.add(u);
                }
            }
        }
        if (alive.isEmpty()) {
            return new Requester(props.getUsername(), session);
        }
        String username = alive.get(ThreadLocalRandom.current().nextInt(alive.size()));
        Session cached = requesterSessions.get(username);
        if (cached != null) {
            return new Requester(username, cached);
        }
        try {
            Session s = auth.login(username, props.getPassword());
            requesterSessions.put(username, s);
            log.info("发起人账号 {} 已登录（池内 {} 个）", username, pool.size());
            return new Requester(username, s);
        } catch (Exception e) {
            requesterDown.add(username);
            log.warn("发起人账号 {} 登录失败，本轮改用主账号：{}", username, e.getMessage());
            return new Requester(props.getUsername(), session);
        }
    }

    // ── 站点主数据（code → 站点节点） ──────────────────────────

    /** 站点编码 → 站点节点（id/stationName/deptName），10 分钟一刷新。 */
    private volatile Map<String, JsonNode> stationCache;
    private volatile Instant stationCacheAt;

    private synchronized Map<String, JsonNode> stationsByCode() {
        if (stationCache != null && stationCacheAt != null
                && Duration.between(stationCacheAt, Instant.now()).toMinutes() < 10) {
            return stationCache;
        }
        stationCache = fetchStations();
        stationCacheAt = Instant.now();
        return stationCache;
    }

    private Map<String, JsonNode> fetchStations() {
        CallResult r = http.get("/iot/robotStation/options", session.token());
        if ((r.bizCode() == 401 || r.bizCode() == 403)) {
            invalidateSession();
            ensureLogin();
            r = http.get("/iot/robotStation/options", session.token());
        }
        Map<String, JsonNode> map = new LinkedHashMap<>();
        if (!r.transportOk() || r.bizCode() != 200 || r.data() == null) {
            log.warn("取站点主数据失败：{} {}", r.bizCode(), r.message());
            return map;
        }
        JsonNode arr = r.data().path("stations");
        if (arr.isArray()) {
            for (JsonNode s : arr) {
                String code = s.path("stationCode").asText("");
                if (!code.isBlank()) {
                    map.put(code, s);
                }
            }
        }
        log.info("站点主数据已加载：{} 个站点", map.size());
        return map;
    }

    /**
     * 建单成功后留痕：配送单正本在 HIS 库，这里只建一条 ROBOT 实例引用单号，
     * 终态由 {@link #reconcileRobot(JsonNode)} 对账回写。
     */
    private void persistOrder(BizSimProperties.RobotDispatch.Trip trip, int priority, double loadKg,
                              String orderNo, CallResult r, String applyName, String fromName, String toName,
                              String requester) {
        if (persist == null) {
            return;
        }
        try {
            String title = trip.getGoodsName() + "（" + fromName + " → " + toName + "）";
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("requester", requester);
            detail.put("applyStationCode", trip.getApplyStationCode());
            detail.put("fromStationCode", trip.getFromStationCode());
            detail.put("toStationCode", trip.getToStationCode());
            detail.put("sourceDeptName", applyName);
            detail.put("goodsType", trip.getGoodsType());
            detail.put("fromStation", fromName);
            detail.put("toStation", toName);
            detail.put("priority", priority);
            detail.put("boxCount", trip.getBoxCount());
            detail.put("loadKg", loadKg);
            String detailJson = http.mapper().writeValueAsString(detail);
            String idem = "ROBOT:" + (orderNo.isBlank() ? trip.getGoodsName() + ":" + System.nanoTime() : orderNo);

            Long instanceId = persist.startInstance(new SimPersistService.InstanceCreate(
                    "ROBOT", title, null, null, null, applyName, null,
                    orderNo, "建单", null, idem, detailJson));
            persist.appendSteps(instanceId, List.of(new SimPersistService.StepRecord(
                    "建单", "站点", "/iot/robotDispatch/create", r.bizCode(), null, true, null, title)));
            persist.bumpDaily("ROBOT", "total", 1, null);
        } catch (Exception e) {
            log.warn("[simlab-persist] 机器人实例留痕失败: {}", e.getMessage());
        }
    }

    /** 按 HIS 任务单对账：把仿真实例的在途状态回写成签收/取消/异常。 */
    private void reconcileRobot(JsonNode records) {
        if (persist == null || records == null || !records.isArray()) {
            return;
        }
        try {
            for (JsonNode n : records) {
                String orderNo = n.path("orderNo").asText("");
                if (orderNo.isBlank()) {
                    continue;
                }
                com.cs.simlab.persist.entity.SimRunInstance row = persist.findByRefNo("ROBOT", orderNo);
                if (row == null) {
                    continue;
                }
                int st = n.path("status").asInt(0);
                String status = switch (st) {
                    case 4 -> "SUCCESS";
                    case 5 -> "CANCELLED";
                    case 6 -> "ABORTED";
                    default -> "RUNNING";
                };
                if (!"RUNNING".equals(status)) {
                    persist.reconcileStatus(row.getId(), status, STATUS_LABEL.get(st),
                            st == 6 ? n.path("errorMsg").asText("配送异常") : null);
                }
            }
        } catch (Exception e) {
            log.warn("[simlab-persist] 机器人实例对账失败: {}", e.getMessage());
        }
    }

    /**
     * 车队水位快照：待调度单数、执行中单数、车队规模。
     *
     * <p>旧逻辑把「待调度 + 已派单 + 配送中」一起当积压，10 台车全在跑就判满、整轮停造单，
     * 结果车队跑完一波就断供几十秒到几分钟，看板上一会派一会不派。现在只卡两件事：
     * 一是待调度队列深度（保证车一空就有单可接），二是执行中总数上限（防止真堆成山）。
     */
    private record Board(int pending, int busy, int fleet) {

        int total() {
            return pending + busy;
        }

        boolean hasRoom(BizSimProperties.RobotDispatch cfg) {
            int f = Math.max(1, fleet);
            // 待调度队列目标：车队的 40%，最少 3 单，保证车回桩后 10 秒内就能接到下一趟
            int pendingTarget = Math.max(3, (int) Math.round(f * 0.4));
            // 执行中总数上限沿用 backlogRatio（车队 × 1.5），超了才真断供
            int totalCap = (int) Math.ceil(f * cfg.getBacklogRatio());
            return pending < pendingTarget && total() < totalCap;
        }
    }

    /** 拉车队规模与任务单状态分布；HIS 查询失败时返回 null，按「允许建单」处理，不让接口抖动把发生器卡死。 */
    private Board loadBoard() {
        ensureLogin();
        int fleet = fleetSize();
        lastFleetSize = fleet;
        int pending = countByStatus(1);
        int assigned = countByStatus(2);
        int delivering = countByStatus(3);
        if (pending < 0 || assigned < 0 || delivering < 0) {
            return null;
        }
        int busy = assigned + delivering;
        lastPending = pending;
        lastInFlight = pending + busy;
        return new Board(pending, busy, fleet);
    }

    /**
     * 按状态取单据总数。
     *
     * <p>不能拿 listPage 第一页 records 去数状态：HIS 的列表最多回 200 条且按业务排序，
     * 新单不一定在第一页；之前误判「在途只有 1 单」，发生器就无脑造单把队列堆到几百张。
     * 这里直接用分页的 total，每类一次请求，pageSize=1 不拉明细。
     */
    private int countByStatus(int status) {
        ObjectNode body = http.mapper().createObjectNode();
        body.put("pageNum", 1);
        body.put("pageSize", 1);
        body.put("status", status);
        CallResult r = postWithRelogin("/iot/robotDispatch/listPage", body.toString());
        if (!r.transportOk() || r.bizCode() != 200 || r.data() == null) {
            boardError = "任务单统计失败：" + r.bizCode() + " " + r.message();
            return -1;
        }
        boardError = "";
        return r.data().path("total").asInt(0);
    }

    /** 拉取 HIS 任务单列表（最近 500 条）；接口异常时记 boardError 并返回 null，不抛断补单循环。 */
    private JsonNode fetchOrders() {
        ensureLogin();
        ObjectNode body = http.mapper().createObjectNode();
        body.put("pageNum", 1);
        body.put("pageSize", 500);
        CallResult r = postWithRelogin("/iot/robotDispatch/listPage", body.toString());
        if (!r.transportOk() || r.bizCode() != 200) {
            boardError = "任务单查询失败：" + r.bizCode() + " " + r.message();
            return null;
        }
        boardError = "";
        return r.data().path("records");
    }

    private int fleetSize() {
        CallResult r = http.get("/iot/robotDispatch/fleet", session.token());
        if ((r.bizCode() == 401 || r.bizCode() == 403) && session != null) {
            invalidateSession();
            ensureLogin();
            r = http.get("/iot/robotDispatch/fleet", session.token());
        }
        if (!r.transportOk() || r.bizCode() != 200 || !r.data().isArray()) {
            return 0;
        }
        return r.data().size();
    }

    private CallResult postWithRelogin(String path, String body) {
        return postWithRelogin(path, body, session);
    }

    /**
     * 用指定身份 POST：发起人账号没有 {@code iot:robotDispatch:apply} 时退回主账号建单，
     * 一个账号缺权不该让整条仿真流量停摆。
     */
    private CallResult postWithRelogin(String path, String body, Session as) {
        CallResult r = http.post(path, as.token(), body);
        if (as != session && (r.bizCode() == 401 || r.bizCode() == 403)) {
            log.warn("发起人身份被拒（{} {}），改由主账号建单", r.bizCode(), r.message());
            return postWithRelogin(path, body, session);
        }
        if ((r.bizCode() == 401 || r.bizCode() == 403) && session != null) {
            invalidateSession();
            ensureLogin();
            r = http.post(path, session.token(), body);
        }
        return r;
    }

    // ── 会话 ────────────────────────────────────────────────

    private synchronized void ensureLogin() {
        if (session != null && !session.token().isBlank()) {
            return;
        }
        http = new JsonHttp(props.getBaseUrl());
        auth = new AuthClient(http);
        session = auth.login(props.getUsername(), props.getPassword());
    }

    private synchronized void invalidateSession() {
        session = null;
        if (http != null) {
            http.close();
        }
        http = null;
        auth = null;
    }

    // ── 看板 ────────────────────────────────────────────────

    public Map<String, Object> status() {
        BizSimProperties.RobotDispatch cfg = props.getRobotDispatch();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("running", running);
        m.put("uptimeSec", startedAt == null ? 0 : Duration.between(startedAt, Instant.now()).getSeconds());
        m.put("fleetSize", lastFleetSize);
        m.put("inFlight", lastInFlight);
        m.put("pending", lastPending);
        Map<String, Object> conf = new LinkedHashMap<>();
        conf.put("intervalSeconds", cfg.getIntervalMinSeconds() + "-" + cfg.getIntervalMaxSeconds());
        conf.put("backlogRatio", cfg.getBacklogRatio());
        conf.put("nightUrgentRatio", cfg.getNightUrgentRatio());
        conf.put("trips", cfg.getTrips().size());
        conf.put("requesters", cfg.getRequesters() == null ? 0 : cfg.getRequesters().size());
        m.put("config", conf);
        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("created", created.sum());
        metrics.put("failed", failed.sum());
        metrics.put("skippedBacklog", skippedBacklog.sum());
        m.put("metrics", metrics);
        m.put("orders", List.copyOf(recent));
        m.put("failures", List.copyOf(failures));
        m.put("boardError", boardError);
        return m;
    }

    // ── KPI 聚合（评估层：同一批订单跑两版选车算法，用这组指标对照） ──

    /** 单据状态码 → 标签，与 HIS RobotDispatchStatusEnum 口径一致。 */
    private static final Map<Integer, String> STATUS_LABEL = Map.of(
            1, "待调度", 2, "已派单", 3, "配送中", 4, "已签收", 5, "已取消", 6, "异常");

    /**
     * 调度 KPI 快照：状态分布、已完成单的时长/排队/里程均值与中位值、按车分组的完成效率。
     * 数据源是 HIS 任务单列表（totalSec/queueSec/rideSec/odometerM 由 TASK_COMPLETE 事件回写），
     * 仿真器不另起一份统计口径；HIS 不可达时只返回 error，不抛异常。
     */
    public synchronized Map<String, Object> metrics() {
        ensureLogin();
        Map<String, Object> m = new LinkedHashMap<>();
        JsonNode records = fetchOrders();
        if (records == null || !records.isArray()) {
            m.put("error", boardError);
            return m;
        }
        reconcileRobot(records);

        Map<String, Integer> statusCounts = new LinkedHashMap<>();
        STATUS_LABEL.forEach((k, v) -> statusCounts.put(v, 0));
        int completed = 0, cancelled = 0, abnormal = 0, urgent = 0;
        List<Integer> totalSecs = new ArrayList<>();
        List<Integer> queueSecs = new ArrayList<>();
        List<Integer> rideSecs = new ArrayList<>();
        List<Double> odometers = new ArrayList<>();
        // robotNo → [完成单数, 时长累计秒, 排队累计秒]
        Map<String, int[]> robotTrips = new LinkedHashMap<>();
        Map<String, Double> robotMeters = new LinkedHashMap<>();

        for (JsonNode n : records) {
            int st = n.path("status").asInt(0);
            statusCounts.merge(STATUS_LABEL.getOrDefault(st, "未知"), 1, Integer::sum);
            if (n.path("priority").asInt(1) == 3) {
                urgent++;
            }
            if (st != 4) {
                if (st == 5) {
                    cancelled++;
                } else if (st == 6) {
                    abnormal++;
                }
                continue;
            }
            completed++;
            addPositive(totalSecs, n, "totalSec");
            addPositive(queueSecs, n, "queueSec");
            addPositive(rideSecs, n, "rideSec");
            double meters = n.path("odometerM").asDouble(0);
            if (meters > 0) {
                odometers.add(meters);
            }
            String robot = n.path("robotNo").asText("");
            if (!robot.isBlank()) {
                int[] agg = robotTrips.computeIfAbsent(robot, k -> new int[3]);
                agg[0]++;
                agg[1] += n.path("totalSec").asInt(0);
                agg[2] += n.path("queueSec").asInt(0);
                robotMeters.merge(robot, meters, Double::sum);
            }
        }

        m.put("total", records.size());
        m.put("statusCounts", statusCounts);
        m.put("completed", completed);
        m.put("cancelled", cancelled);
        m.put("abnormal", abnormal);
        m.put("urgent", urgent);
        m.put("urgentRatio", records.size() == 0 ? 0d
                : Math.round(urgent * 1000.0 / records.size()) / 10.0);
        m.put("avgTotalSec", avgInt(totalSecs));
        m.put("medianTotalSec", medianInt(totalSecs));
        m.put("avgQueueSec", avgInt(queueSecs));
        m.put("avgRideSec", avgInt(rideSecs));
        m.put("avgOdometerM", avgDouble(odometers));
        m.put("totalOdometerM", round1(odometers.stream().mapToDouble(Double::doubleValue).sum()));

        List<Map<String, Object>> byRobot = new ArrayList<>();
        for (Map.Entry<String, int[]> e : robotTrips.entrySet()) {
            Map<String, Object> r = new LinkedHashMap<>();
            int[] agg = e.getValue();
            r.put("robotNo", e.getKey());
            r.put("completed", agg[0]);
            r.put("avgTotalSec", agg[0] == 0 ? 0 : Math.round(agg[1] * 1.0 / agg[0]));
            r.put("avgQueueSec", agg[0] == 0 ? 0 : Math.round(agg[2] * 1.0 / agg[0]));
            r.put("totalOdometerM", round1(robotMeters.getOrDefault(e.getKey(), 0d)));
            byRobot.add(r);
        }
        byRobot.sort((a, b) -> String.valueOf(a.get("robotNo")).compareTo(String.valueOf(b.get("robotNo"))));
        m.put("byRobot", byRobot);

        // 最近单据明细：列表本身已按优先级、创建时间倒序，取前 15 条给看板表格。
        List<Map<String, Object>> recentOrders = new ArrayList<>();
        int limit = Math.min(15, records.size());
        for (int i = 0; i < limit; i++) {
            JsonNode n = records.get(i);
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("orderNo", n.path("orderNo").asText(""));
            r.put("sourceDeptName", n.path("sourceDeptName").asText(""));
            r.put("goodsName", n.path("goodsName").asText(""));
            r.put("fromStation", n.path("fromStation").asText(""));
            r.put("toStation", n.path("toStation").asText(""));
            r.put("priorityLabel", n.path("priorityLabel").asText(""));
            r.put("statusLabel", n.path("statusLabel").asText(""));
            r.put("robotNo", n.path("robotNo").asText(""));
            r.put("boxCount", n.path("boxCount").asInt(0));
            r.put("loadKg", n.path("loadKg").asDouble(0));
            r.put("totalSec", n.path("totalSec").asInt(0));
            r.put("createTime", n.path("createTime").asText(""));
            recentOrders.add(r);
        }
        m.put("recentOrders", recentOrders);

        m.put("fleetSize", lastFleetSize);
        m.put("inFlight", lastInFlight);
        Map<String, Object> gen = new LinkedHashMap<>();
        gen.put("created", created.sum());
        gen.put("failed", failed.sum());
        gen.put("skippedBacklog", skippedBacklog.sum());
        m.put("generator", gen);
        m.put("error", boardError);
        return m;
    }

    private static void addPositive(List<Integer> list, JsonNode n, String field) {
        int v = n.path(field).asInt(0);
        if (v > 0) {
            list.add(v);
        }
    }

    private static double avgInt(List<Integer> xs) {
        return xs.isEmpty() ? 0d : Math.round(xs.stream().mapToInt(Integer::intValue).average().orElse(0) * 10) / 10.0;
    }

    private static double avgDouble(List<Double> xs) {
        return xs.isEmpty() ? 0d : Math.round(xs.stream().mapToDouble(Double::doubleValue).average().orElse(0) * 10) / 10.0;
    }

    private static int medianInt(List<Integer> xs) {
        if (xs.isEmpty()) {
            return 0;
        }
        List<Integer> sorted = new ArrayList<>(xs);
        java.util.Collections.sort(sorted);
        int mid = sorted.size() / 2;
        return sorted.size() % 2 == 1 ? sorted.get(mid) : (sorted.get(mid - 1) + sorted.get(mid)) / 2;
    }

    private void addFailure(String goods, String step, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("at", HHMM.format(LocalTime.now()));
        m.put("goods", goods);
        m.put("step", step);
        m.put("message", message == null ? "" : message);
        failures.add(0, m);
        while (failures.size() > 30) {
            failures.remove(failures.size() - 1);
        }
    }

    private boolean isNight() {
        int hour = LocalTime.now().getHour();
        return hour >= 21 || hour < 7;
    }

    private static String priorityLabel(int code) {
        return switch (code) {
            case 2 -> "批量补货";
            case 3 -> "急送";
            default -> "常规";
        };
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private void sleepSeconds(int sec) throws InterruptedException {
        Thread.sleep(Math.max(1, sec) * 1000L);
    }
}
