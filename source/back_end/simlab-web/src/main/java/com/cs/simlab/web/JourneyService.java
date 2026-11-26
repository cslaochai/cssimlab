package com.cs.simlab.web;

import com.cs.simlab.biz.auth.AuthClient;
import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.biz.journey.JourneyRunner;
import com.cs.simlab.biz.journey.MasterDataService;
import com.cs.simlab.biz.journey.RolePool;
import com.cs.simlab.biz.journey.RoleSession;
import com.cs.simlab.biz.persona.PersonaFactory;
import com.cs.simlab.common.http.JsonHttp;
import com.cs.simlab.common.metric.MetricsRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.LongAdder;

/**
 * 门诊全链路仿真：一个进程里持续造「当前时刻真实在跑的门诊」。
 *
 * <p>和剧本引擎的分工：剧本是单点请求（造人、护理排班），这里是跨岗位的一条龙——
 * 建档、挂号、收费、签到、分诊、接诊、结诊、发药，每一步都是真实接口、真实事务。
 *
 * <p>两套档位共用同一份链路：
 * <ul>
 *   <li>journey：几个循环各自把一个患者走完全程，适合验证链路完整性与稳态造数；</li>
 *   <li>pipeline：岗位分段流水线，各站独立并发，适合压测与模拟真实排队。</li>
 * </ul>
 */
public class JourneyService {

    private static final Logger log = LoggerFactory.getLogger(JourneyService.class);

    private final BizSimProperties props;
    private final JsonHttp http;
    private final AuthClient auth;
    private final MetricsRegistry metrics = new MetricsRegistry();
    private final Random random = new Random();

    private volatile RolePool pool;
    private volatile MasterDataService master;
    private volatile JourneyRunner runner;

    private volatile boolean running;
    private volatile Instant startedAt;
    private volatile String mode = "journey";
    private ExecutorService workers;

    /** 漏斗：每级各算各的，一眼能看出断在哪。 */
    private final LongAdder attempted = new LongAdder();
    private final LongAdder registered = new LongAdder();
    private final LongAdder checkedIn = new LongAdder();
    private final LongAdder consulted = new LongAdder();
    private final LongAdder billed = new LongAdder();
    private final LongAdder dispensed = new LongAdder();
    private final LongAdder labDone = new LongAdder();
    private final LongAdder inspectionDone = new LongAdder();
    private final LongAdder succeeded = new LongAdder();

    private final List<Map<String, Object>> recentFailures = new CopyOnWriteArrayList<>();

    public JourneyService(BizSimProperties props) {
        this.props = props;
        this.http = new JsonHttp(props.getBaseUrl());
        this.auth = new AuthClient(http);
    }

    /** 登录各岗位、刷号源。失败不抛出：看板会显示缺哪个岗位。 */
    public synchronized void init() {
        if (runner != null) {
            return;
        }
        pool = RolePool.build(props, http, auth);
        master = new MasterDataService(props, http);
        master.refreshSlots(pool.one("admin"), pool.one("scheduler"), pool.one("outpatient"));
        ensureDoctorCerts();
        runner = new JourneyRunner(props, http, master, pool, metrics);
        log.info("门诊链路就绪：岗位 {}，号源 {} 个", pool.snapshot(), master.slotCount());
    }

    /** 医生签名不可用时审方/发药/检验记账必然失败：没证书的先建密钥对，再统一提交 CA。 */
    private void ensureDoctorCerts() {
        BizSimProperties.Journey cfg = props.getJourney();
        com.cs.simlab.biz.journey.CertSeeder seeder =
                new com.cs.simlab.biz.journey.CertSeeder(http, cfg.getSignPin());
        java.util.Map<Long, String> doctors = new java.util.LinkedHashMap<>();
        if (cfg.getDoctorId() != null && cfg.getDoctorId() > 0) {
            doctors.put(cfg.getDoctorId(), cfg.getDoctorName());
        }
        if (cfg.getClinics() != null) {
            for (BizSimProperties.Journey.Clinic c : cfg.getClinics()) {
                if (c.getDoctorId() != null && c.getDoctorId() > 0) {
                    doctors.putIfAbsent(c.getDoctorId(), c.getDoctorName());
                }
            }
        }
        for (java.util.Map.Entry<Long, String> e : doctors.entrySet()) {
            seeder.ensureIssued(pool.one("itadmin"), e.getKey(), e.getValue(), cfg.getDeptId(), cfg.getDeptName());
            // HIS 拒绝用系统初始口令签名，换成本人 PIN（已换过的按 PIN 错误识别，幂等）
            seeder.ensurePin(pool.doctorNamed(cfg.getDeptId(), e.getValue()), cfg.getSignPin(), pinCandidates());
        }
        // 医技出报告要签：检验报告审核、检查报告审核都是「谁审谁签」，技师没有证书同样办不了
        ensureStaffCert(seeder, pool.one("lab"), "医学检验科");
        ensureStaffCert(seeder, pool.one("inspection"), "放射科");
        // 放射诊断医师写报告/审核报告同样要签
        ensureStaffCert(seeder, pool.one("radiodoc"), "放射科");
        ensureStaffCert(seeder, pool.one("radioaudit"), "放射科");
    }

    private void ensureStaffCert(com.cs.simlab.biz.journey.CertSeeder seeder,
                                 com.cs.simlab.biz.journey.RoleSession staff, String deptName) {
        if (staff == null) {
            return;
        }
        seeder.ensureIssued(pool.one("itadmin"), staff.employeeId(), staff.realName(),
                staff.deptId(), deptName);
        seeder.ensurePin(staff, props.getJourney().getSignPin(), pinCandidates());
    }

    /** 换 PIN 时 HIS 认「本人当前 PIN」：先试系统初始口令，再试配置里的上一版。 */
    private java.util.List<String> pinCandidates() {
        java.util.List<String> out = new java.util.ArrayList<>();
        out.add("123456");
        String prev = props.getJourney().getPreviousSignPin();
        if (prev != null && !prev.isBlank()) {
            out.add(prev);
        }
        return out;
    }

    public synchronized Map<String, Object> once() {
        init();
        attempted.increment();
        JourneyRunner.Trace t = runner.run(PersonaFactory.next(), true, random.nextBoolean());
        account(t);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("success", t.success());
        m.put("failedStep", t.failedStep());
        m.put("failedReason", t.failedReason());
        Map<String, Object> sess = new LinkedHashMap<>();
        sess.put("patientId", t.session().patientId);
        sess.put("patientNo", t.session().patientNo);
        sess.put("registId", t.session().registId);
        sess.put("queueId", t.session().queueId);
        sess.put("recordId", t.session().recordId);
        sess.put("prescriptionId", t.session().prescriptionId);
        sess.put("stage", t.session().stage);
        m.put("session", sess);
        m.put("steps", t.steps());
        return m;
    }

    /**
     * 边角用例：主链路只证明「正常路径没坏」，这一组专门撞异常分支。
     * 批量跑一遍，返回每条用例的预期、结论与耗时。
     */
    public synchronized Map<String, Object> edge() {
        init();
        com.cs.simlab.biz.journey.EdgeScenarios scenarios =
                new com.cs.simlab.biz.journey.EdgeScenarios(props, http, master, pool, runner);
        java.util.List<Map<String, Object>> results = scenarios.runAll();
        int failed = 0;
        for (Map<String, Object> r : results) {
            if (!Boolean.TRUE.equals(r.get("pass"))) {
                failed++;
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("total", results.size());
        m.put("failed", failed);
        m.put("cases", results);
        return m;
    }

    /**
     * 死亡证明四态链路：开证 → 审核 → 签发 → 打印 → 死因上报 → 作废 → 重开。
     */
    public synchronized Map<String, Object> deathCert() {
        init();
        com.cs.simlab.biz.journey.DeathCertificateScenarios scenarios =
                new com.cs.simlab.biz.journey.DeathCertificateScenarios(http, pool);
        java.util.List<Map<String, Object>> results = scenarios.runAll();
        int failed = 0;
        for (Map<String, Object> r : results) {
            if (!Boolean.TRUE.equals(r.get("pass"))) {
                failed++;
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("total", results.size());
        m.put("failed", failed);
        m.put("cases", results);
        return m;
    }

    /**
     * 死亡登记（住院死亡登记簿）链路：候选 → 底稿 → 草稿 → 确认 → 回查 → 作废重登，
     * 以及「缺尸体处理方式/非疾病死亡未报公安/一住院一条登记」等闸门用例。
     */
    public synchronized Map<String, Object> death() {
        init();
        com.cs.simlab.biz.journey.DeathRegisterScenarios scenarios =
                new com.cs.simlab.biz.journey.DeathRegisterScenarios(http, pool);
        java.util.List<Map<String, Object>> results = scenarios.runAll();
        int failed = 0;
        for (Map<String, Object> r : results) {
            if (!Boolean.TRUE.equals(r.get("pass"))) {
                failed++;
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("total", results.size());
        m.put("failed", failed);
        m.put("cases", results);
        return m;
    }

    public synchronized Map<String, Object> financeEdge() {
        init();
        com.cs.simlab.biz.journey.EdgeScenarios base =
                new com.cs.simlab.biz.journey.EdgeScenarios(props, http, master, pool, runner);
        com.cs.simlab.biz.journey.FinanceScenarios finance =
                new com.cs.simlab.biz.journey.FinanceScenarios(props, http, pool, base);
        return collect(finance.runAll());
    }

    /** 收费域第二批：混合支付、部分退费、余额、收款码、欠费、退费申请。 */
    public synchronized Map<String, Object> moneyEdge() {
        init();
        com.cs.simlab.biz.journey.EdgeScenarios base =
                new com.cs.simlab.biz.journey.EdgeScenarios(props, http, master, pool, runner);
        com.cs.simlab.biz.journey.MoneyEdgeScenarios money =
                new com.cs.simlab.biz.journey.MoneyEdgeScenarios(props, http, pool, base);
        return collect(money.runAll());
    }

    /** 药事库存链：过期批次、发药账面自洽、调拨、供应商退货、盘点。 */
    public synchronized Map<String, Object> pharmacyEdge() {
        init();
        com.cs.simlab.biz.journey.EdgeScenarios base =
                new com.cs.simlab.biz.journey.EdgeScenarios(props, http, master, pool, runner);
        com.cs.simlab.biz.journey.PharmacyEdgeScenarios pharmacy =
                new com.cs.simlab.biz.journey.PharmacyEdgeScenarios(props, http, pool, base);
        return collect(pharmacy.runAll());
    }

    /** 医技闭环：标本未接收/未拍完抢先出报告、报告发布后改动、重复审核、发布报告验签。 */
    public synchronized Map<String, Object> medtechEdge() {
        init();
        com.cs.simlab.biz.journey.EdgeScenarios base =
                new com.cs.simlab.biz.journey.EdgeScenarios(props, http, master, pool, runner);
        com.cs.simlab.biz.journey.MedTechEdgeScenarios medtech =
                new com.cs.simlab.biz.journey.MedTechEdgeScenarios(http, pool, base);
        return collect(medtech.runAll());
    }

    private Map<String, Object> collect(java.util.List<Map<String, Object>> results) {
        int failed = 0;
        for (Map<String, Object> r : results) {
            if (!Boolean.TRUE.equals(r.get("pass"))) {
                failed++;
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("total", results.size());
        m.put("failed", failed);
        m.put("cases", results);
        return m;
    }

    public synchronized Map<String, Object> start(String mode, int concurrency, int minutes) {
        if (running) {
            throw new IllegalStateException("链路仿真已在运行，先停止");
        }
        init();
        if (master.slotCount() == 0) {
            throw new IllegalStateException("当天没有可用号源，补号失败：检查 journey.dept-id/doctor-id/room-id");
        }
        this.mode = "pipeline".equalsIgnoreCase(mode) ? "pipeline" : "journey";
        resetCounters();
        startedAt = Instant.now();
        running = true;
        workers = Executors.newVirtualThreadPerTaskExecutor();
        long deadline = minutes <= 0 ? Long.MAX_VALUE : System.currentTimeMillis() + minutes * 60_000L;
        int n = Math.max(1, concurrency);
        for (int i = 0; i < n; i++) {
            workers.submit(() -> loop(deadline, n <= 1));
        }
        log.info("门诊链路仿真启动：mode={} concurrency={} minutes={}（{}）", this.mode, n, minutes,
                n <= 1 ? "门诊节奏" : "压测档");
        return status();
    }

    private void loop(long deadline, boolean paced) {
        while (running && System.currentTimeMillis() < deadline) {
            if (paced && !inBusinessHours()) {
                log.info("当前不在门诊时段 {}-{}，等待下一个门诊时段",
                        props.getJourney().getBusinessStart(), props.getJourney().getBusinessEnd());
                sleep(600_000L);
                continue;
            }
            attempted.increment();
            JourneyRunner.Trace t;
            try {
                t = runner.run(PersonaFactory.next(), true, random.nextBoolean());
            } catch (Exception e) {
                pushFailure("异常", e.getMessage());
                sleep(1000);
                continue;
            }
            account(t);
            // 门诊节奏：患者是一位一位来的，上一位走完隔几分钟才来下一位；
            // 压测档（并发 > 1）才用连点式的短间隔。
            sleep(paced ? nextPaceMillis() : 800 + random.nextInt(1200));
        }
        if (System.currentTimeMillis() >= deadline) {
            stop();
        }
    }

    /** 门诊间隔：上午密集、午后稀疏，再叠加一点随机抖动。 */
    private long nextPaceMillis() {
        BizSimProperties.Journey cfg = props.getJourney();
        int min = Math.max(10, cfg.getPaceMinSeconds());
        int max = Math.max(min + 10, cfg.getPaceMaxSeconds());
        int hour = java.time.LocalTime.now().getHour();
        double factor = hour < 11 ? 0.7 : hour < 13 ? 1.6 : 1.1;
        int base = min + random.nextInt(max - min + 1);
        return Math.round(base * factor * 1000L);
    }

    private boolean inBusinessHours() {
        BizSimProperties.Journey cfg = props.getJourney();
        java.time.LocalTime now = java.time.LocalTime.now();
        java.time.LocalTime start = java.time.LocalTime.parse(cfg.getBusinessStart());
        java.time.LocalTime end = java.time.LocalTime.parse(cfg.getBusinessEnd());
        return !now.isBefore(start) && !now.isAfter(end);
    }

    private void account(JourneyRunner.Trace t) {
        if (t.success()) {
            succeeded.increment();
        } else {
            pushFailure(t.failedStep(), t.failedReason());
        }
        String stage = t.session().stage;
        if (t.session().registId > 0) {
            registered.increment();
        }
        switch (stage) {
            case "签到", "分诊", "接诊", "结诊", "缴费", "发药", "检验", "检查" -> checkedIn.increment();
            default -> {
            }
        }
        switch (stage) {
            case "接诊", "结诊", "缴费", "发药", "检验", "检查" -> consulted.increment();
            default -> {
            }
        }
        switch (stage) {
            case "缴费", "发药", "检验", "检查" -> billed.increment();
            default -> {
            }
        }
        if (t.session().dispensed) {
            dispensed.increment();
        }
        if (t.session().laboratoryRecordId > 0) {
            labDone.increment();
        }
        if (t.session().executionId > 0) {
            inspectionDone.increment();
        }
    }

    private void pushFailure(String step, String reason) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("time", java.time.LocalTime.now().withNano(0).toString());
        row.put("step", step == null ? "" : step);
        row.put("reason", reason == null ? "" : reason);
        recentFailures.add(0, row);
        while (recentFailures.size() > 20) {
            recentFailures.remove(recentFailures.size() - 1);
        }
    }

    public synchronized void stop() {
        if (!running) {
            return;
        }
        running = false;
        if (workers != null) {
            workers.shutdownNow();
        }
        log.info("门诊链路仿真停止，成功会话 {} / 发起 {}", succeeded.sum(), attempted.sum());
    }

    public boolean isRunning() {
        return running;
    }

    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("running", running);
        m.put("mode", mode);
        m.put("uptimeSec", running && startedAt != null
                ? java.time.Duration.between(startedAt, Instant.now()).getSeconds() : 0);
        m.put("roles", pool == null ? Map.of() : pool.snapshot());
        m.put("slots", master == null ? 0 : master.slotCount());
        Map<String, Object> pace = new LinkedHashMap<>();
        pace.put("minSeconds", props.getJourney().getPaceMinSeconds());
        pace.put("maxSeconds", props.getJourney().getPaceMaxSeconds());
        pace.put("business", props.getJourney().getBusinessStart() + "-" + props.getJourney().getBusinessEnd());
        m.put("pace", pace);
        m.put("funnel", funnel());
        m.put("metrics", metrics.snapshot());
        m.put("recentFailures", List.copyOf(recentFailures));
        return m;
    }

    private Map<String, Object> funnel() {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("发起", attempted.sum());
        f.put("挂号", registered.sum());
        f.put("签到", checkedIn.sum());
        f.put("接诊", consulted.sum());
        f.put("结算", billed.sum());
        f.put("发药", dispensed.sum());
        f.put("检验报告", labDone.sum());
        f.put("检查完成", inspectionDone.sum());
        f.put("全程完成", succeeded.sum());
        return f;
    }

    private void resetCounters() {
        attempted.reset();
        registered.reset();
        checkedIn.reset();
        consulted.reset();
        billed.reset();
        dispensed.reset();
        labDone.reset();
        inspectionDone.reset();
        succeeded.reset();
        recentFailures.clear();
        metrics.reset();
    }

    private void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
