package com.cs.simlab.web;

import com.cs.simlab.biz.auth.AuthClient;
import com.cs.simlab.biz.auth.Session;
import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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

    private final BizSimProperties props;
    private JsonHttp http;
    private AuthClient auth;
    private Session session;

    private volatile boolean running;
    private volatile Thread scheduler;
    private volatile Instant startedAt;
    /** 上一次快照的在途单数（待调度+已派单+配送中），给看板看。 */
    private volatile int lastInFlight;
    private volatile int lastFleetSize;
    private volatile String boardError = "";

    private final LongAdder created = new LongAdder();
    private final LongAdder failed = new LongAdder();
    private final LongAdder skippedBacklog = new LongAdder();

    private final List<Map<String, Object>> recent = new CopyOnWriteArrayList<>();
    private final List<Map<String, Object>> failures = new CopyOnWriteArrayList<>();

    public RobotDispatchDemandService(BizSimProperties props) {
        this.props = props;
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
                    if (backlogFull(cfg)) {
                        skippedBacklog.increment();
                        sleepSeconds(30);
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

        int priority = trip.getPriority();
        if (isNight() && priority == 1 && ThreadLocalRandom.current().nextDouble() < cfg.getNightUrgentRatio()) {
            priority = 3;
        }
        // 重量 ±10% 抖动，避免每单都是同一个 9.0kg
        double loadKg = round1(trip.getLoadKg() * (0.9 + ThreadLocalRandom.current().nextDouble() * 0.2));

        ObjectNode body = http.mapper().createObjectNode();
        body.put("sourceType", trip.getSourceType());
        body.put("sourceDeptName", trip.getSourceDeptName());
        body.put("goodsType", trip.getGoodsType());
        body.put("goodsName", trip.getGoodsName());
        body.put("fromStation", trip.getFromStation());
        body.put("toFloor", trip.getToFloor());
        body.put("toStation", trip.getToStation());
        body.put("priority", priority);
        body.put("boxCount", trip.getBoxCount());
        body.put("loadKg", loadKg);
        body.put("autoAssign", true);
        body.put("remark", "仿真需求发生器：" + trip.getSourceDeptName() + " 发起配送");

        CallResult r = postWithRelogin("/iot/robotDispatch/create", body.toString());
        if (!r.transportOk() || r.bizCode() != 200) {
            failed.increment();
            addFailure(trip.getGoodsName(), "建单", r.bizCode() + " " + r.message());
            log.warn("建单失败：{} → {}｜code={} {}", trip.getFromStation(), trip.getToStation(), r.bizCode(), r.message());
            return;
        }
        created.increment();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("at", HHMM.format(LocalTime.now()));
        m.put("source", trip.getSourceDeptName());
        m.put("goodsType", trip.getGoodsType());
        m.put("goodsName", trip.getGoodsName());
        m.put("from", trip.getFromStation());
        m.put("to", trip.getToStation());
        m.put("priority", priorityLabel(priority));
        m.put("boxCount", trip.getBoxCount());
        m.put("loadKg", loadKg);
        recent.add(0, m);
        while (recent.size() > 40) {
            recent.remove(recent.size() - 1);
        }
    }

    /**
     * 积压水位：在途单（待调度 1 / 已派单 2 / 配送中 3）不超过 车队规模 × backlogRatio。
     * 车队规模取 HIS 车队接口；取不到时退回本地兜底值，接口异常不阻断补单。
     */
    private boolean backlogFull(BizSimProperties.RobotDispatch cfg) {
        ensureLogin();
        int fleet = fleetSize();
        lastFleetSize = fleet;
        int threshold = (int) Math.ceil(Math.max(1, fleet) * cfg.getBacklogRatio());

        ObjectNode body = http.mapper().createObjectNode();
        body.put("pageNum", 1);
        body.put("pageSize", 200);
        CallResult r = postWithRelogin("/iot/robotDispatch/listPage", body.toString());
        if (!r.transportOk() || r.bizCode() != 200) {
            boardError = "在途单查询失败：" + r.bizCode() + " " + r.message();
            return false;
        }
        boardError = "";
        JsonNode records = r.data().path("records");
        int inFlight = 0;
        if (records.isArray()) {
            for (JsonNode n : records) {
                int st = n.path("status").asInt(0);
                if (st == 1 || st == 2 || st == 3) {
                    inFlight++;
                }
            }
        }
        lastInFlight = inFlight;
        return inFlight >= threshold;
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
        CallResult r = http.post(path, session.token(), body);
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
        Map<String, Object> conf = new LinkedHashMap<>();
        conf.put("intervalSeconds", cfg.getIntervalMinSeconds() + "-" + cfg.getIntervalMaxSeconds());
        conf.put("backlogRatio", cfg.getBacklogRatio());
        conf.put("nightUrgentRatio", cfg.getNightUrgentRatio());
        conf.put("trips", cfg.getTrips().size());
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
