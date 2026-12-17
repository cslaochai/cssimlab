package com.cs.simlab.biz.engine;

import com.cs.simlab.biz.auth.AuthClient;
import com.cs.simlab.biz.auth.Session;
import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.biz.journey.RolePool;
import com.cs.simlab.biz.persona.Persona;
import com.cs.simlab.biz.persona.PersonaFactory;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.cs.simlab.common.metric.MetricsRegistry;
import com.cs.simlab.common.pool.Pools;
import com.cs.simlab.common.profile.DayCurve;
import com.cs.simlab.common.profile.SimProfile;
import com.cs.simlab.common.scenario.Scenario;
import com.cs.simlab.common.scenario.ScenarioRunner;
import com.cs.simlab.common.scenario.VarContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 业务仿真引擎：一套场景定义，两种执行档位。
 *
 * <p>steady 档按日内曲线每秒派发 N 个「虚拟患者」，每个患者独立走一条完整链路；
 * burst 档用固定数量的虚拟线程死循环打到时长结束。
 * 两者共用同一份场景和同一份指标，切档只改调度，不改剧本——否则「稳态看到的问题」和「压测看到的问题」对不上。
 */
public class BizSimulationEngine {

    private static final Logger log = LoggerFactory.getLogger(BizSimulationEngine.class);
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final BizSimProperties props;
    private final List<Scenario> scenarios;
    private final JsonHttp http;
    private final AuthClient auth;
    private final MetricsRegistry metrics = new MetricsRegistry();
    private final ScenarioRunner runner;
    private final Pools pools = new Pools();

    private final List<Session> sessions = new CopyOnWriteArrayList<>();
    private final AtomicInteger sessionCursor = new AtomicInteger();
    private final Random random;

    /** 主账号（系统管理员）登录态：只读查询和没有业务岗位可用时兜底，不参与业务写操作。 */
    private volatile Session baseSession;

    private volatile SimProfile profile;
    private volatile boolean running;
    private volatile Instant startedAt;
    private ScheduledExecutorService ticker;
    private ExecutorService workers;

    public BizSimulationEngine(BizSimProperties props, List<Scenario> scenarios) {
        this.props = props;
        this.scenarios = scenarios;
        this.random = new Random(props.getSeed() == 0 ? System.nanoTime() : props.getSeed());
        this.http = new JsonHttp(props.getBaseUrl());
        this.auth = new AuthClient(http);
        this.runner = new ScenarioRunner(http, metrics);
        props.getPools().forEach(pools::put);
    }

    public synchronized Map<String, Object> start(SimProfile input) {
        if (running) {
            throw new IllegalStateException("仿真已在运行，先停止再启动");
        }
        if (scenarios.isEmpty()) {
            throw new IllegalStateException("没有加载到任何场景，检查 scenario-dir 或 jar 内 scenarios");
        }
        SimProfile p = input.validate();

        Session base = auth.login(props.getUsername(), props.getPassword());
        baseSession = base;
        sessions.clear();
        if (!props.getPosts().isEmpty()) {
            for (BizSimProperties.Post post : props.getPosts()) {
                sessions.add(auth.switchPost(base.token(), post.getRoleCode(), post.getDeptId()));
            }
        } else {
            // 不再拿管理员账号去 postList/switchPost：管理员只有 10012 一个岗位，登录即在岗，
            // 反复切岗既没有业务含义，又会让看板上像是「管理员在办业务」。
            sessions.add(base);
        }
        // 各岗位账号单独登录并切到配置的那个岗位（角色编码即 login 返回的 currentRole）。
        // 剧本用 postRole 点名要谁；一个账号走不完所有业务，全用 admin 只会得到一片 403。
        for (BizSimProperties.Account a : props.getAccounts()) {
            if (a.getUsername() == null || a.getUsername().isBlank()
                    || a.getUsername().equalsIgnoreCase(props.getUsername())) {
                continue;
            }
            String pwd = (a.getPassword() == null || a.getPassword().isBlank())
                    ? props.getPassword() : a.getPassword();
            try {
                Session s = auth.login(a.getUsername(), pwd);
                String roleCode = a.getRoleCode() != null && !a.getRoleCode().isBlank()
                        ? a.getRoleCode() : RolePool.ROLE_CODES.get(a.getRole());
                if (roleCode != null && !RolePool.ADMIN_ROLE_CODE.equals(roleCode)) {
                    long dept = a.getDeptId() != null ? a.getDeptId() : firstDept(s.token(), roleCode);
                    s = dept > 0 ? auth.switchPost(s.token(), roleCode, dept) : s;
                }
                sessions.add(s);
            } catch (RuntimeException e) {
                log.warn("岗位会话登录失败 {}：{}", a.getUsername(), e.getMessage());
            }
        }
        enrichNursingPools(base);
        log.info("仿真启动：mode={} tps={} concurrency={} minutes={} sessions={}",
                p.mode(), p.tps(), p.concurrency(), p.minutes(), sessions.size());

        metrics.reset();
        profile = p;
        startedAt = Instant.now();
        running = true;

        if (p.burst()) {
            startBurst(p);
        } else if (p.loop()) {
            startLoop(p);
        } else {
            startSteady(p);
        }
        return status();
    }

    /**
     * 护理排班变量池：病区/护士/班次从 HIS 真实目录取，不写死 ID。
     *
     * <p>护士必须属于所选病区的科室（upsert 按科室校验），所以只取第一个病区的在册护士，
     * 不让两个独立池轮转造成跨单元配对被拒；班次只取病区护理册（use_scope=2）。
     */
    private void enrichNursingPools(Session base) {
        try {
            CallResult wards = http.get("/system/ward/selectList", base.token());
            if (wards.bizCode() != 200 || wards.data() == null || !wards.data().isArray()) {
                log.warn("护理病区目录未取到，护理排班剧本跳过：code={} {}", wards.bizCode(), wards.message());
                return;
            }
            JsonNode ward = wards.data().get(0);
            long wardId = ward.path("wardId").asLong(0);
            if (wardId <= 0) {
                return;
            }
            pools.put("wardId", List.of(String.valueOf(wardId)));

            CallResult nurses = http.get("/nursing/schedule/nurseSelectList?unitType=1&unitId=" + wardId,
                    base.token());
            if (nurses.bizCode() == 200 && nurses.data() != null && nurses.data().isArray()) {
                List<String> ids = new ArrayList<>();
                for (JsonNode n : nurses.data()) {
                    long empId = n.path("employeeId").asLong(0);
                    if (empId > 0) {
                        ids.add(String.valueOf(empId));
                    }
                }
                pools.put("nurseEmployeeId", ids);
            }
            CallResult shifts = http.get("/nursing/schedule/nursingShifts", base.token());
            if (shifts.bizCode() == 200 && shifts.data() != null && shifts.data().isArray()) {
                List<String> ids = new ArrayList<>();
                for (JsonNode s : shifts.data()) {
                    long shiftId = s.path("shiftId").asLong(0);
                    if (shiftId > 0) {
                        ids.add(String.valueOf(shiftId));
                    }
                }
                pools.put("shiftId", ids);
            }
            log.info("护理排班池已填充：病区 {}（{}），护士 {} 人，班次 {} 个",
                    ward.path("wardName").asText(""), wardId,
                    pools.sizes().getOrDefault("nurseEmployeeId", 0),
                    pools.sizes().getOrDefault("shiftId", 0));
        } catch (Exception e) {
            log.warn("填充护理排班池失败：{}", e.getMessage());
        }
    }

    public boolean isRunning() {
        return running;
    }

    public synchronized void stop() {
        if (!running) {
            return;
        }
        running = false;
        if (ticker != null) {
            ticker.shutdownNow();
        }
        if (workers != null) {
            workers.shutdownNow();
        }
        log.info("仿真停止");
    }

    private void startBurst(SimProfile p) {
        long deadline = deadline(p);
        workers = Executors.newVirtualThreadPerTaskExecutor();
        for (int i = 0; i < p.concurrency(); i++) {
            workers.submit(() -> {
                while (running && System.currentTimeMillis() < deadline) {
                    runOnce();
                }
                if (System.currentTimeMillis() >= deadline) {
                    stop();
                }
            });
        }
    }

    /**
     * 常驻循环：concurrency 个虚拟线程各自不停地跑剧本，中间随机停顿。
     * 停顿是这条档位和 burst 的唯一差别——人不会 0 毫秒连点两次，没停顿的流量一眼是机器。
     */
    private void startLoop(SimProfile p) {
        long deadline = deadline(p);
        workers = Executors.newVirtualThreadPerTaskExecutor();
        for (int i = 0; i < p.concurrency(); i++) {
            workers.submit(() -> {
                while (running && System.currentTimeMillis() < deadline) {
                    runOnce();
                    sleepQuietly(300 + random.nextInt(1200));
                }
                if (System.currentTimeMillis() >= deadline) {
                    stop();
                }
            });
        }
    }

    private void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void startSteady(SimProfile p) {
        long deadline = deadline(p);
        workers = Executors.newVirtualThreadPerTaskExecutor();
        ticker = Executors.newSingleThreadScheduledExecutor();
        ticker.scheduleAtFixedRate(() -> {
            if (!running) {
                return;
            }
            if (System.currentTimeMillis() >= deadline) {
                stop();
                return;
            }
            double weight = DayCurve.weight(LocalTime.now());
            int due = (int) Math.round(p.tps() * weight);
            due = Math.max(1, Math.min(p.concurrency(), due));
            for (int i = 0; i < due; i++) {
                workers.submit(this::runOnce);
            }
        }, 0, 1, TimeUnit.SECONDS);
    }

    private long deadline(SimProfile p) {
        return p.minutes() <= 0
                ? Long.MAX_VALUE
                : System.currentTimeMillis() + p.minutes() * 60_000L;
    }

    private void runOnce() {
        try {
            if (sessions.isEmpty()) {
                return;
            }
            Scenario scenario = pickScenario();
            Session session = pickSession(scenario);
            VarContext ctx = newContext(session);
            ScenarioRunner.Outcome outcome = runner.run(scenario, ctx, session.token());
            if (!outcome.success()) {
                log.debug("场景 {} 在步骤 {} 中断：code={} {}", scenario.id(), outcome.failedStep(),
                        outcome.code(), outcome.message());
            }
        } catch (Exception e) {
            log.warn("场景执行异常：{}", e.toString());
        }
    }

    private VarContext newContext(Session session) {
        VarContext ctx = new VarContext();
        ctx.put("roleCode", session.roleCode());
        ctx.put("deptId", session.deptId());
        ctx.put("date", LocalDate.now().toString());
        ctx.put("weekStart", LocalDate.now().with(DayOfWeek.MONDAY).toString());
        ctx.put("ts", java.time.LocalDateTime.now().format(TS));
        ctx.put("uuid", UUID.randomUUID().toString());
        // 每次运行一个新「人」：建档、挂号、收费用的是同一个人，下一次运行就是另一个人
        Persona persona = PersonaFactory.next();
        ctx.put("pName", persona.name());
        ctx.put("pGender", String.valueOf(persona.gender()));
        ctx.put("pBirth", persona.birthDate().toString());
        ctx.put("pId", persona.idCard());
        ctx.put("pPhone", persona.phone());
        ctx.put("pNation", persona.nation());
        ctx.put("pMarital", String.valueOf(persona.maritalStatus()));
        ctx.put("pOccupation", persona.occupation());
        ctx.put("pBlood", persona.bloodType());
        ctx.put("pAddr", persona.address());
        for (String name : props.getPools().keySet()) {
            String value = pools.next(name);
            if (value != null) {
                ctx.put(name, value);
            }
        }
        return ctx;
    }

    private Scenario pickScenario() {
        int total = 0;
        for (Scenario s : scenarios) {
            total += Math.max(0, s.weight());
        }
        if (total <= 0) {
            return scenarios.get(random.nextInt(scenarios.size()));
        }
        int hit = random.nextInt(total);
        for (Scenario s : scenarios) {
            hit -= Math.max(0, s.weight());
            if (hit < 0) {
                return s;
            }
        }
        return scenarios.get(scenarios.size() - 1);
    }

    /**
     * 按剧本要求的岗位挑会话；剧本没写 postRole 就优先在业务岗位里轮转。
     * 管理员会话只在没有别的会话时兜底——它只读，不该成为业务剧本的执行人。
     * 找不到匹配岗位时退回轮转，并让 403 如实出现在指标里——那是配置问题，不该被悄悄吞掉。
     */
    private Session pickSession(Scenario scenario) {
        String role = scenario.postRole();
        if (role == null || role.isBlank()) {
            List<Session> staff = sessions.stream()
                    .filter(s -> !RolePool.ADMIN_ROLE_CODE.equals(s.roleCode()))
                    .toList();
            if (!staff.isEmpty()) {
                return staff.get(Math.floorMod(sessionCursor.getAndIncrement(), staff.size()));
            }
            if (baseSession != null) {
                return baseSession;
            }
            return sessions.get(Math.floorMod(sessionCursor.getAndIncrement(), sessions.size()));
        }
        List<Session> matched = sessions.stream()
                .filter(s -> role.equalsIgnoreCase(s.roleCode()))
                .toList();
        if (matched.isEmpty()) {
            return sessions.get(Math.floorMod(sessionCursor.getAndIncrement(), sessions.size()));
        }
        return matched.get(Math.floorMod(sessionCursor.getAndIncrement(), matched.size()));
    }

    /** 账号在某个角色下的第一个科室：accounts 没配 deptId 时用它把岗位切准。 */
    private long firstDept(String token, String roleCode) {
        try {
            for (AuthClient.PostRef ref : auth.postList(token)) {
                if (roleCode.equals(ref.roleCode())) {
                    return ref.deptId();
                }
            }
        } catch (RuntimeException ignore) {
            // 取不到岗位清单就退回账号默认岗位，别让启动卡在切岗上
        }
        return 0;
    }

    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        SimProfile p = profile;
        m.put("running", running);
        m.put("mode", p == null ? null : p.mode());
        m.put("tpsTarget", p == null ? props.getDefaultTps() : p.tps());
        m.put("concurrency", p == null ? props.getDefaultConcurrency() : p.concurrency());
        m.put("minutes", p == null ? props.getDefaultMinutes() : p.minutes());
        m.put("uptimeSec", running && startedAt != null
                ? java.time.Duration.between(startedAt, Instant.now()).getSeconds() : 0);
        m.put("sessions", sessions.size());
        m.put("pools", pools.sizes());
        m.put("now", DayCurve.describe());

        List<Map<String, Object>> list = scenarios.stream()
                .map(s -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("id", s.id());
                    row.put("name", s.name());
                    row.put("weight", s.weight());
                    row.put("steps", s.steps().size());
                    return row;
                })
                .toList();
        m.put("scenarios", list);
        m.put("metrics", metrics.snapshot());
        return m;
    }
}
