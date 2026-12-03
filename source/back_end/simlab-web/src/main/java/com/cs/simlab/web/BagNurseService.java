package com.cs.simlab.web;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.biz.journey.RolePool;
import com.cs.simlab.biz.journey.RoleSession;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.LongAdder;

/**
 * 换瓶护士：轮询 HIS 的换瓶待办，模拟「看到告警 → 走到床旁 → 换上新袋 → 在 HIS 上执行」。
 *
 * <p>这是整条闭环里唯一由人完成的动作。泵只会停在那里等，HIS 只会把告警挂到床位上，
 * 真正让输液继续的是护士这一步：她带着新袋过去，换完在 HIS 点执行，HIS 才下发 BAG_CHANGED，
 * 泵收到指令回补余量、重新滴起来。
 *
 * <p>用多个岗位会话分别轮询：护士的数据范围是本科室，心内护士只能看到心内的泵。
 * 拿护士长会话只会看到本科室，拿单一的某个护士账号会漏掉别的病区——所以这里按岗位池逐个查，
 * 谁看得到就由谁去换，等价于「全院值班护士各看各的待办」。
 */
@Component
public class BagNurseService {

    private static final Logger log = LoggerFactory.getLogger(BagNurseService.class);
    private static final DateTimeFormatter HHMM = DateTimeFormatter.ofPattern("HH:mm:ss");

    /** 参与轮询的岗位别名，按这个顺序查；同一床任务谁先看到谁接。 */
    private static final List<String> NURSE_ALIASES = List.of("nurse", "nurse2", "assetnurse", "headnurse");

    private final BizSimProperties props;
    private final JourneyService journey;
    private final JsonHttp http;

    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    /** 正在路上的任务：同一条待办不派两个护士（HIS 侧也有条件更新兜底，这里是省一次无效请求）。 */
    private final Set<Long> inflight = ConcurrentHashMap.newKeySet();
    private final List<Map<String, Object>> recent = new CopyOnWriteArrayList<>();
    private final List<String> failures = new CopyOnWriteArrayList<>();

    private final LongAdder seen = new LongAdder();
    private final LongAdder completed = new LongAdder();
    private final LongAdder failed = new LongAdder();
    private final LongAdder walkedSeconds = new LongAdder();

    @Value("${cs-sim.bag-nurse.enabled:true}")
    private boolean enabled;
    @Value("${cs-sim.bag-nurse.auto-start:true}")
    private boolean autoStart;
    @Value("${cs-sim.bag-nurse.poll-seconds:15}")
    private int pollSeconds;
    @Value("${cs-sim.bag-nurse.walk-min-seconds:20}")
    private int walkMinSeconds;
    @Value("${cs-sim.bag-nurse.walk-max-seconds:90}")
    private int walkMaxSeconds;
    @Value("${cs-sim.bag-nurse.bag-min-ml:250}")
    private int bagMinMl;
    @Value("${cs-sim.bag-nurse.bag-max-ml:500}")
    private int bagMaxMl;
    /** 护理岗位都没配到泵所在科室时的兜底：用管理员会话全院查（演示环境要能看到闭环跑完）。 */
    @Value("${cs-sim.bag-nurse.admin-fallback:true}")
    private boolean adminFallback;

    private volatile boolean running;
    private volatile Instant startedAt;
    private volatile Thread scheduler;
    private volatile String lastPickRole = "";

    public BagNurseService(BizSimProperties props, JourneyService journey) {
        this.props = props;
        this.journey = journey;
        this.http = new JsonHttp(props.getBaseUrl());
    }

    @PostConstruct
    public void init() {
        if (!enabled || !autoStart) {
            log.info("换瓶护士未自动启动（enabled={}，auto-start={}）", enabled, autoStart);
            return;
        }
        start(0);
    }

    @PreDestroy
    public void stopOnExit() {
        stop();
    }

    // ── 生命周期 ────────────────────────────────────────────

    public synchronized Map<String, Object> start(int minutes) {
        if (!enabled) {
            Map<String, Object> out = status();
            out.put("message", "cs-sim.bag-nurse.enabled=false，未启动");
            return out;
        }
        if (running) {
            return status();
        }
        running = true;
        startedAt = Instant.now();
        scheduler = Thread.ofPlatform().name("bag-nurse-scheduler").daemon(true).start(this::loop);
        log.info("换瓶护士启动：每 {} 秒查一次待办，走 {}~{} 秒到床旁，新袋 {}~{}ml",
                pollSeconds, walkMinSeconds, walkMaxSeconds, bagMinMl, bagMaxMl);
        return status();
    }

    public synchronized Map<String, Object> stop() {
        if (!running) {
            return status();
        }
        running = false;
        Thread s = scheduler;
        if (s != null) {
            s.interrupt();
        }
        log.info("换瓶护士停止轮询（已在路上的护士继续换完）");
        return status();
    }

    private void loop() {
        try {
            while (running) {
                try {
                    sweep();
                } catch (Exception e) {
                    addFailure("-", "轮询异常", e.getClass().getSimpleName() + ": " + e.getMessage());
                    log.debug("换瓶待办轮询失败：{}", e.getMessage());
                }
                Thread.sleep(Math.max(3, pollSeconds) * 1000L);
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        log.info("换瓶护士调度器退出");
    }

    // ── 一轮轮询 ────────────────────────────────────────────

    /**
     * 把各岗位看到的待办汇总去重后派给虚拟线程。
     * 先收齐再派：同一床可能被两个护士岗位同时看到，先派出去的算接单，另一个跳过。
     */
    private void sweep() {
        List<RoleSession> sessions = nurseSessions();
        if (sessions.isEmpty()) {
            return;
        }
        Map<Long, Task> tasks = new LinkedHashMap<>();
        for (RoleSession s : sessions) {
            collect(s, tasks);
        }
        if (tasks.isEmpty() && adminFallback) {
            RoleSession admin = adminSession();
            if (admin != null) {
                collect(admin, tasks);
                if (!tasks.isEmpty()) {
                    lastPickRole = "admin(全院兜底)";
                }
            }
        }
        if (tasks.isEmpty()) {
            return;
        }
        for (Task t : tasks.values()) {
            if (inflight.contains(t.eventId)) {
                continue;
            }
            seen.increment();
            workers.submit(() -> walkAndChange(t));
        }
    }

    private void collect(RoleSession session, Map<Long, Task> into) {
        CallResult r = http.get("/iot/bagTask/list", session.token());
        if (r.bizCode() != 200) {
            addFailure(session.realName(), "查待办", r.bizCode() + " " + r.message());
            return;
        }
        JsonNode data = r.data();
        if (data == null || !data.isArray()) {
            return;
        }
        for (JsonNode n : data) {
            long id = n.path("eventId").asLong(0);
            if (id <= 0 || into.containsKey(id)) {
                continue;
            }
            Task t = new Task();
            t.eventId = id;
            t.session = session;
            t.deviceNo = n.path("deviceNo").asText("");
            t.bedNo = n.path("bedNo").asText("");
            t.detail = n.path("detail").asText("");
            t.waitSeconds = n.path("waitSeconds").asLong(0);
            into.put(id, t);
            lastPickRole = session.role() + "/" + session.realName();
        }
    }

    private void walkAndChange(Task t) {
        if (!inflight.add(t.eventId)) {
            return;
        }
        int walk = ThreadLocalRandom.current().nextInt(
                Math.min(walkMinSeconds, walkMaxSeconds),
                Math.max(walkMinSeconds, walkMaxSeconds) + 1);
        try {
            Thread.sleep(walk * 1000L);
            walkedSeconds.add(walk);

            int bagMl = ThreadLocalRandom.current().nextInt(
                    Math.min(bagMinMl, bagMaxMl), Math.max(bagMinMl, bagMaxMl) + 1);
            ObjectNode body = http.mapper().createObjectNode();
            body.put("eventId", t.eventId);
            body.put("newBagVolumeMl", bagMl);
            body.put("remark", (t.bedNo.isBlank() ? "" : t.bedNo + "床 ") + "换瓶 " + bagMl + "ml");

            CallResult r = http.post("/iot/bagTask/complete", t.session.token(), body.toString());
            boolean ok = r.bizCode() == 200;
            if (ok) {
                completed.increment();
            } else {
                failed.increment();
                addFailure(t.session.realName(), "执行换瓶 " + t.deviceNo, r.bizCode() + " " + r.message());
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("at", HHMM.format(LocalTime.now()));
            m.put("eventId", t.eventId);
            m.put("deviceNo", t.deviceNo);
            m.put("bedNo", t.bedNo);
            m.put("nurse", t.session.realName());
            m.put("role", t.session.role());
            m.put("waitSec", t.waitSeconds);
            m.put("walkSec", walk);
            m.put("bagMl", bagMl);
            m.put("ok", ok);
            m.put("detail", t.detail);
            if (!ok) {
                m.put("message", r.bizCode() + " " + r.message());
            }
            recent.add(0, m);
            while (recent.size() > 40) {
                recent.remove(recent.size() - 1);
            }
            log.info("换瓶{}：{} {}床 新袋 {}ml，护士 {}（走到床旁 {}s，告警已等 {}s）",
                    ok ? "完成" : "失败", t.deviceNo, t.bedNo, bagMl, t.session.realName(), walk, t.waitSeconds);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            failed.increment();
            addFailure(t.session.realName(), "换瓶异常 " + t.deviceNo, e.getClass().getSimpleName() + ": " + e.getMessage());
            log.warn("换瓶执行异常：{}", e.getMessage());
        } finally {
            inflight.remove(t.eventId);
        }
    }

    // ── 岗位 ────────────────────────────────────────────────

    private List<RoleSession> nurseSessions() {
        RolePool pool = journey.pool();
        if (pool == null) {
            try {
                journey.init();
                pool = journey.pool();
            } catch (Exception e) {
                addFailure("-", "初始化岗位", e.getMessage());
                return List.of();
            }
        }
        if (pool == null) {
            return List.of();
        }
        List<RoleSession> out = new ArrayList<>();
        Set<String> dedupe = new LinkedHashSet<>();
        for (String alias : NURSE_ALIASES) {
            for (RoleSession s : pool.all(alias)) {
                // 同一个账号可能同时配了 nurse/nurse2 两个别名，按「token+角色」去重，别重复查
                if (dedupe.add(s.token() + "|" + s.roleCode())) {
                    out.add(s);
                }
            }
        }
        return out;
    }

    private RoleSession adminSession() {
        RolePool pool = journey.pool();
        return pool == null ? null : pool.one("admin");
    }

    private void addFailure(String who, String step, String message) {
        String line = HHMM.format(LocalTime.now()) + " " + who + " " + step + "：" + message;
        failures.add(0, line);
        while (failures.size() > 30) {
            failures.remove(failures.size() - 1);
        }
    }

    // ── 看板 ────────────────────────────────────────────────

    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", enabled);
        m.put("running", running);
        m.put("uptimeSec", startedAt == null ? 0 : Duration.between(startedAt, Instant.now()).getSeconds());
        m.put("pollSeconds", pollSeconds);
        m.put("walkSeconds", walkMinSeconds + "-" + walkMaxSeconds);
        m.put("bagMl", bagMinMl + "-" + bagMaxMl);
        m.put("lastPickRole", lastPickRole);
        m.put("inflight", inflight.size());
        int nurseCount = 0;
        try {
            nurseCount = nurseSessions().size();
        } catch (Exception ignored) {
        }
        m.put("nurseSessions", nurseCount);
        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("seen", seen.sum());
        metrics.put("completed", completed.sum());
        metrics.put("failed", failed.sum());
        metrics.put("avgWalkSec", completed.sum() == 0 ? 0 : walkedSeconds.sum() / Math.max(1, seen.sum()));
        m.put("metrics", metrics);
        m.put("recent", List.copyOf(recent));
        m.put("failures", List.copyOf(failures));
        return m;
    }

    /** 一条待换瓶的泵告警，连同接单的护士会话。 */
    private static final class Task {
        private long eventId;
        private RoleSession session;
        private String deviceNo;
        private String bedNo;
        private String detail;
        private long waitSeconds;
    }
}
