package com.cs.simlab.web;

import com.cs.simlab.biz.auth.AuthClient;
import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.biz.journey.ArchiveScenarios;
import com.cs.simlab.biz.journey.JourneyRunner;
import com.cs.simlab.biz.journey.LoopWalker;
import com.cs.simlab.biz.journey.MasterDataService;
import com.cs.simlab.biz.journey.NurseRosterService;
import com.cs.simlab.biz.journey.NurseRosterTopUpService;
import com.cs.simlab.biz.journey.PharmacyStockSweeper;
import com.cs.simlab.biz.journey.ProcurementSweeper;
import com.cs.simlab.biz.journey.DraftOverdueSweeper;
import com.cs.simlab.biz.journey.StaleConsultSweeper;
import com.cs.simlab.biz.journey.DutyDoctorRosterService;
import com.cs.simlab.biz.journey.DutyRosterService;
import com.cs.simlab.biz.journey.AllergyWriter;
import com.cs.simlab.biz.journey.RolePool;
import com.cs.simlab.biz.journey.RoleSession;
import com.cs.simlab.biz.journey.VisitSession;
import com.cs.simlab.persist.SimPersistService;
import com.cs.simlab.biz.insurance.MssInsuranceClient;
import com.cs.simlab.biz.persona.AllergyFactory;
import com.cs.simlab.biz.persona.Persona;
import com.cs.simlab.biz.persona.PersonaFactory;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.cs.simlab.common.loop.LoopLoader;
import com.cs.simlab.common.loop.LoopSpec;
import com.cs.simlab.common.metric.MetricsRegistry;
import com.cs.simlab.device.device.DeviceRuntime;
import com.cs.simlab.device.device.InfusionDevice;
import com.cs.simlab.device.engine.DevicePlatformEngine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.LocalDate;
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
    /** 设备侧运行时：换机成功后由业务侧驱动"旧泵充电、新泵接管"。 */
    private final DevicePlatformEngine devices;
    /** 上一次轮询到的在用绑定（设备编号），用来 diff 出手工换绑。 */
    private final java.util.Set<String> boundDevices = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final MetricsRegistry metrics = new MetricsRegistry();
    private final Random random;
    /** 留痕持久化：实例/环节落 hn_simlab；留痕库不可用时不影响仿真主流程。 */
    private SimPersistService persist;

    /** HIS 库只读端口：目录类基础数据直读库（读走库、写走接口）。 */
    private com.cs.simlab.biz.hisread.HisReadPort hisRead;

    private volatile RolePool pool;
    private volatile MasterDataService master;
    /** 医保局端参保开户：新患者建档前先在 CSMIS 落档案，否则个账刷不动。 */
    private final MssInsuranceClient insurance;
    /** 启动时从 HIS 解析出的出诊矩阵（拉不到退回 yml）。 */
    private volatile List<com.cs.simlab.biz.config.BizSimProperties.Journey.Dept> rosterDepts;
    private volatile JourneyRunner runner;
    /** 闭环定义：启动后第一次访问时加载，改 YAML 重启即生效（不做热加载，闭环不是配置中心）。 */
    private volatile List<LoopSpec> loops;
    /** 药房库存水位巡检器；首次巡检时按当时的岗位池建一次。 */
    private volatile PharmacyStockSweeper stockSweeper;
    /** 采购需求巡检器；首次巡检时按当时的岗位池建一次。 */
    private volatile ProcurementSweeper procurementSweeper;
    /** 设备维保巡检器；首次巡检时按当时的岗位池建一次。 */
    private volatile com.cs.simlab.biz.journey.EquipmentMaintainSweeper maintainSweeper;
    /** 超时催办办理器；首次巡检时按当时的岗位池建一次。 */
    private volatile DraftOverdueSweeper draftSweeper;
    /** 就诊超时强结诊器；首次巡检时按当时的岗位池建一次。 */
    private volatile StaleConsultSweeper staleConsultSweeper;
    /** 最近一轮催办办理汇总，看板只读展示。 */
    private volatile Map<String, Object> lastDraftWatch = Map.of();
    /** 危急值闭环办理器；首次巡检时按当时的岗位池建一次。 */
    private volatile com.cs.simlab.biz.journey.CriticalValueSweeper criticalValueSweeper;
    /** 最近一轮危急值办理汇总，看板只读展示。 */
    private volatile Map<String, Object> lastCriticalValueWatch = Map.of();
    /** 设备告警处理巡检器；首次巡检时按当时的岗位池建一次。 */
    private volatile com.cs.simlab.biz.journey.DeviceAlarmSweeper deviceAlarmSweeper;
    /** 最近一轮设备告警处理汇总，看板只读展示。 */
    private volatile Map<String, Object> lastDeviceAlarmWatch = Map.of();
    /** 护理排班仿真；首次触发时建一次，之后复用同一批已登录的排班账号。 */
    private volatile NurseRosterService nurseRoster;
    /** 全院总值班仿真；同样懒建，四条线各用各的归口账号。 */
    private volatile DutyRosterService dutyRoster;
    /** 科室医生值班在岗仿真；懒建，写班走科室排班员、审核走管理员。 */
    private volatile DutyDoctorRosterService dutyDoctorRoster;
    /** 医技岗在岗仿真；懒建，结构同医生实例，岗位类别与角色码走 duty-tech 配置。 */
    private volatile DutyDoctorRosterService dutyTechRoster;
    /** 行政/前台岗在岗仿真；懒建，结构同医生实例，岗位类别与角色码走 duty-admin 配置。 */
    private volatile DutyDoctorRosterService dutyAdminRoster;
    /** 医技岗在岗排班：懒建，平时门诊链路一条医技在岗请求都不发。 */
    public DutyDoctorRosterService dutyTechRoster() {
        DutyDoctorRosterService s = this.dutyTechRoster;
        if (s == null) {
            synchronized (this) {
                if (dutyTechRoster == null) {
                    if (this.pool == null) {
                        this.init(false);
                    }
                    JsonHttp http = new JsonHttp(props.getBaseUrl());
                    dutyTechRoster = new DutyDoctorRosterService(props, http, props.getDutyTech());
                    dutyTechRoster.setRuleReader(pool.one("admin"));
                }
                s = dutyTechRoster;
            }
        }
        return s;
    }

    /** 护理花名册补齐：给多病区科室按缺额补造护士档案 + 岗位 + 账号。懒建。 */
    private volatile NurseRosterTopUpService nurseRosterTopUp;

    private volatile boolean running;
    private volatile Instant startedAt;
    private volatile String mode = "journey";
    /** 可复诊患者池：新建的患者跑完就进来，之后优先从池里取，不再无限建档案。 */
    private final com.cs.simlab.biz.journey.PatientPool patientPool = new com.cs.simlab.biz.journey.PatientPool();
    /** 当日新建患者计数：超过上限就只复诊，宁可空转也不凑档案数。 */
    private final java.util.concurrent.atomic.AtomicInteger newPatientToday =
            new java.util.concurrent.atomic.AtomicInteger();
    private volatile LocalDate newPatientDate = LocalDate.now();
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

    /** 当前号源池对应的营业日；跨天后要重铺，否则第二天一早全是昨天的过期号段。 */
    private volatile java.time.LocalDate poolDate;

    /** 门诊预约簿：给未来几天提前约号，一天只铺一轮（null 表示本进程还没铺过）。 */
    private volatile com.cs.simlab.biz.journey.OpdAppointBook appointBook;
    private volatile java.time.LocalDate appointBookDay;
    private volatile Map<String, Object> appointBookStats = Map.of();
    /** 重复预约号收口最近一次结果（看板只读）。 */
    private volatile Map<String, Object> appointCleanupStats = Map.of();

    /** 预约到院台：把当天已约未到院的号接回门诊链路（预约 → 到院 → 缴费 → 签到 的那一环）。 */
    private volatile com.cs.simlab.biz.journey.AppointArrivalDesk arrivalDesk;
    /** 日终结转最近一次执行结果（看板显示「积压收口了没有」）。 */
    private volatile Map<String, Object> dayEndSettleStats = Map.of();
    /** 日终结转当天的日期标记：同一个营业日只跑一次，进程重启过夜后自动重跑。 */
    private volatile java.time.LocalDate dayEndSettleDay;

    /** 开诊就绪清单：逐科室的排班/诊室/分诊护士/签到账号，缺的科室今天不放号。 */
    private volatile Map<String, Object> readinessStats = Map.of();
    /** 开机核对门诊护理周表的结果（今日出诊科室 / 本周已满 / 补排了几个科几天）。 */
    private volatile Map<String, Object> opdNurseStats = Map.of();

    /** 员工签到仿真（仿真侧打卡器）：读当天已发布上班班次，用员工本人账号打签到/签退。 */
    private volatile com.cs.simlab.biz.journey.StaffAttendanceSim attendanceSim;
    /** 最近一轮打卡仿真结果（观察台只读）。 */
    private volatile Map<String, Object> attendanceStats = Map.of();

    /** 上次装配链路的时间；HIS 未就绪时用它给重建降温，避免每个请求都全量重登。 */
    private volatile long lastInitAt;

    /** init(true) 的最小间隔：一次建池要登两百多个账号（3~4 分钟），比它短的强制重建只会互相打断。 */
    private static final long FORCE_REBUILD_MIN_MS = 300_000L;

    public JourneyService(BizSimProperties props, DevicePlatformEngine devices) {
        this.props = props;
        this.devices = devices;
        this.random = new Random(props.getSeed() == 0 ? System.nanoTime() : props.getSeed());
        this.http = new JsonHttp(props.getBaseUrl());
        this.auth = new AuthClient(http);
        this.insurance = new MssInsuranceClient(props.getInsurance());
    }

    /** 装配层注入留痕服务（构造器不带持久化，保持业务引擎可脱离数据库单测）。 */
    public void setPersist(SimPersistService persist) {
        this.persist = persist;
    }

    /**
     * 装配层注入 HIS 库只读端口：目录类基础数据（药品、检验/检查项目）直读库。
     *
     * <p>读走库、写走 HIS 接口：库只用来「看清事实」，新增/修改/删除仍然只能调接口。
     */
    public void setHisRead(com.cs.simlab.biz.hisread.HisReadPort hisRead) {
        this.hisRead = hisRead;
    }

    /** 登录各岗位、刷号源。失败不抛出：看板会显示缺哪个岗位。 */
    public synchronized void init() {
        init(false);
    }

    public synchronized void init(boolean force) {
        // 上一次装配时 HIS 还没起来，岗位池是空的：这次必须重建，否则号源池永远 0，
        // 表现就是「门诊怎么点都不开工」，其实造数端一直缺岗位账号。
        boolean poolEmpty = pool == null || pool.snapshot().isEmpty();
        if (runner != null && !force) {
            if (!poolEmpty) {
                return;
            }
            // HIS 没恢复时别让每个请求都重登四十多个账号
            if (System.currentTimeMillis() - lastInitAt < 60_000L) {
                return;
            }
        }
        // force 也要节流：急诊/病区每轮 tick 一见缺岗位就 init(true)，建一次池要登两百多个账号（3~4 分钟），
        // 上一个还没建完下一轮又来，池子每轮从零开始，coder/stat 这类排在花名册末尾的岗位永远等不到。
        // 只在池子已经能用时节流；池子是空的就必须让它重建（否则 HIS 一恢复也没人去补）。
        if (force && runner != null && !poolEmpty
                && System.currentTimeMillis() - lastInitAt < FORCE_REBUILD_MIN_MS) {
            return;
        }
        lastInitAt = System.currentTimeMillis();
        String adminToken = null;
        try {
            adminToken = auth.login(props.getUsername(), props.getPassword()).token();
        } catch (Exception e) {
            log.warn("管理员登录失败，出诊矩阵退回 yml 兜底：{}", e.getMessage());
        }
        rosterDepts = new com.cs.simlab.biz.journey.ClinicRosterService(props, http).resolve(adminToken);
        RolePool rebuilt = RolePool.build(props, http, auth, rosterDepts);
        // 建池失败（HIS 在重启、全账号登录被熔断）时不要拿空池盖掉现有能用的岗位池：
        // 一旦盖掉，号源、急诊、病案所有链路一起变「没有岗位」，而 HIS 只是短暂重启。
        if (rebuilt.snapshot().isEmpty() && pool != null && !pool.snapshot().isEmpty()) {
            log.warn("重建岗位池为空（HIS 不可达或账号全部登录失败），保留现有岗位池 {} 个岗位", pool.snapshot().size());
            lastInitAt = System.currentTimeMillis();
            return;
        }
        pool = rebuilt;
        master = new MasterDataService(props, http);
        master.setRosterDepts(rosterDepts);
        // 药品/检验/检查目录直读 HIS 库（读走库），库不可用才退回 selectList 接口
        master.setHisRead(hisRead);
        // 开班按科室用自己的排班员：科室排班员是 data_scope=3，跨科开班会被 HIS 判越权。
        master.setDeptScheduler(pool::schedulerFor);
        // 补排班按「科室 × 医生」逐条写，必须用不受科室范围限制的岗位（医务调配员 10045）。
        // 科室排班员 data_scope=3，只能排本科室：用它给全院补班会 41/42 个科被拒，
        // 结果全天的号源、预约、分诊全挤在一个科室。
        master.setHospitalScheduler(pool.one("hr"));
        // 连续夜班上限要读 /system/staffPlanRule（staff:planRule:list）：全院的排班岗和科室排班员都没这个菜单，
        // 统一用系统管理员读一次全量规则，按「单元 + 班次」缓存，写班时不再请求
        master.setRuleReader(pool.one("admin"));
        if (!pool.has("hr")) {
            log.warn("没有配置全院排班岗位（医务调配员 10045）：只能给排班员本科室补班，其余科室当天不开诊");
        }
        master.refreshSlots(pool.one("admin"), pool.one("scheduler"), pool.one("outpatient"), pool.registrar());
        // 开机第一件事：今天哪些科室出诊、这些科室的门诊护理周表排没排、没排的日子补上。
        // 不先做这一步，后面「拉分诊当班表」拉到的就是空表，签到只能退回配置里那几个账号。
        ensureOpdNurseRoster();
        warmPatientPool();
        // 今天谁在门诊分诊，是护理排班排出来的：先拉当班表，再决定用谁的账号签到/分诊。
        Map<Long, com.cs.simlab.biz.journey.TriageRoster.Duty> duty = Map.of();
        if (props.getJourney().isTriageRoster()) {
            duty = new java.util.LinkedHashMap<>(new com.cs.simlab.biz.journey.TriageRoster(props, http)
                    .load(pool, rosterDepts, java.time.LocalDate.now()));
        }
        // 开诊前最后一道闸：逐科室核对「医生排班 / 诊室 / 分诊护士当班 / 签到账号」，
        // 缺分诊的科室先补班，补不上就今天不放号——挂了也签不了到，等于造假单。
        checkReadiness(duty);
        pool.attachOnDutyTriage(duty);
        ensureDoctorCerts();
        runner = new JourneyRunner(props, http, master, pool, metrics, insurance);
        poolDate = java.time.LocalDate.now();
        // 开诊前先收口昨天及以前的遗留：没到院的预约号判爽约、一分未收的挂号费账单作废。
        // HIS 自己的结转挂在 00:10，开发机上那个点服务没开，不补这一刀就天天积一批「待收费」。
        dayEndSettle(false);
        // 未来几天的号是「提前约」出去的：这一步铺完，HIS 的预约看板才有数
        seedAppointBook();
        // 一次性收口：清掉历史多轮铺号堆出来的同日重复预约号（开关默认关）
        seedAppointCleanup();
        log.info("门诊链路就绪：岗位 {}，号源 {} 个", pool.snapshot(), master.slotCount());
    }

    /**
     * 门诊护理周表：开机第一件事——今天哪个科有分诊护士上班、这周哪几天全空。
     *
     * <p>顺序照真医院走：先看今天出诊的科室 → 读这些科室门诊单元（unitType=2）的护理周表 →
     * 空着的日子用本科室护士长补白班、提交、报科护士长/护理部主任审核发布 →
     * 补完的周表就是分诊台的真实当班，下一步读它登岗位。
     *
     * <p>幂等：本周已经七格都有人的科室只读不写；今天有人、只是本周其余日子空着的科室，
     * 也一并补齐——门诊排班本来就是一周一铺，不是一天一排。
     *
     * <p>只碰门诊单元，不动病区夜班（病区是另一套人力模型，顺手重排会打乱夜班连续性）。
     */
    private void ensureOpdNurseRoster() {
        if (!props.getJourney().isOpdNurseRoster() || master == null
                || rosterDepts == null || rosterDepts.isEmpty()) {
            return;
        }
        java.time.LocalDate today = java.time.LocalDate.now();
        java.time.LocalDate monday = today.minusDays(today.getDayOfWeek().getValue() - 1L);
        java.util.Map<Long, Integer> units = master.deptUnitCounts();
        com.cs.simlab.biz.journey.TriageSeeder seeder = new com.cs.simlab.biz.journey.TriageSeeder(props, http);
        int budget = Math.max(0, props.getJourney().getOpdNurseRosterMaxDepts());
        int checked = 0;
        int weekFull = 0;
        int seededDepts = 0;
        int seededDays = 0;
        int noHeadNurse = 0;
        java.util.List<String> problems = new java.util.ArrayList<>();
        for (BizSimProperties.Journey.Dept d : rosterDepts) {
            if (d == null || d.getId() == null || d.getId() <= 0) {
                continue;
            }
            long deptId = d.getId();
            // 今天不出诊的科室不排：门诊护理排的是「给当天开诊的科配分诊台」
            if (units.getOrDefault(deptId, 0) <= 0) {
                continue;
            }
            checked++;
            com.cs.simlab.biz.journey.RoleSession head = pool.headNurseFor(deptId);
            if (head == null) {
                noHeadNurse++;
                problems.add(d.getName() + "：没有本科室护士长账号，排不了门诊护理班");
                continue;
            }
            if (seededDepts >= budget) {
                continue;
            }
            try {
                com.cs.simlab.biz.journey.RoleSession auditor = nurseRoster().auditSession(deptId);
                com.cs.simlab.biz.journey.TriageSeeder.WeekResult r =
                        seeder.seedWeek(head, auditor, deptId, monday);
                if (r.filledDays().isEmpty()) {
                    if (r.ok()) {
                        weekFull++;
                    } else {
                        problems.add(d.getName() + "：" + r.message());
                    }
                } else if (r.ok()) {
                    seededDepts++;
                    seededDays += r.filledDays().size();
                } else {
                    problems.add(d.getName() + "：" + r.filledDays().size() + " 天补进，但未全部生效（" + r.message() + "）");
                }
            } catch (Exception e) {
                problems.add(d.getName() + "：补班异常 " + e.getMessage());
            }
        }
        java.util.Map<String, Object> stats = new java.util.LinkedHashMap<>();
        stats.put("date", today.toString());
        stats.put("weekStart", monday.toString());
        stats.put("checkedDepts", checked);
        stats.put("weekFull", weekFull);
        stats.put("seededDepts", seededDepts);
        stats.put("seededDays", seededDays);
        stats.put("noHeadNurse", noHeadNurse);
        stats.put("problems", problems.size() > 12 ? problems.subList(0, 12) : problems);
        opdNurseStats = stats;
        log.info("门诊护理周表核对：今日出诊 {} 个科室，本周七格已满 {}，补排 {} 个科室共 {} 天，缺护士长 {} 个",
                checked, weekFull, seededDepts, seededDays, noHeadNurse);
    }

    /**
     * 开诊前核对并补齐「今天这个科能不能真的接一个病人走完全程」。
     *
     * <p>顺序是硬的：先补分诊班（缺人的科室用本科室护士长补今天的白班并发布），
     * 再按补完的当班表登分诊岗，最后才核对签到账号——不补班就登不进人，核对也查不出账号。
     * 核对不过的科室从号源里摘掉：挂了号没人分诊，患者会永远停在候诊。
     */
    private void checkReadiness(Map<Long, com.cs.simlab.biz.journey.TriageRoster.Duty> duty) {
        if (master == null || rosterDepts == null || rosterDepts.isEmpty()) {
            return;
        }
        java.time.LocalDate today = java.time.LocalDate.now();
        Map<Long, Integer> units = master.deptUnitCounts();
        Map<Long, Integer> rooms = master.deptRoomCounts();
        Map<Long, String> notes = new LinkedHashMap<>();
        // ① 缺分诊护士的科室补一班（只补有班次、有人力的，最多 readiness-seed-max-depts 个）
        if (props.getJourney().isReadinessSeedClinic()) {
            com.cs.simlab.biz.journey.TriageSeeder seeder =
                    new com.cs.simlab.biz.journey.TriageSeeder(props, http);
            int budget = seeder.maxDepts();
            int seeded = 0;
            for (BizSimProperties.Journey.Dept d : rosterDepts) {
                if (d == null || d.getId() == null || d.getId() <= 0 || seeded >= budget) {
                    continue;
                }
                long deptId = d.getId();
                if (units.getOrDefault(deptId, 0) <= 0 || duty.containsKey(deptId)) {
                    continue;
                }
                try {
                    com.cs.simlab.biz.journey.RoleSession auditor = nurseRoster().auditSession(deptId);
                    com.cs.simlab.biz.journey.TriageSeeder.Result r =
                            seeder.seed(pool.headNurseFor(deptId), auditor, deptId, today);
                    if (r.ok() && r.employeeId() > 0) {
                        duty.put(deptId, new com.cs.simlab.biz.journey.TriageRoster.Duty(
                                deptId, r.employeeId(), r.nurseName()));
                        notes.put(deptId, "补排 " + r.shiftName());
                        seeded++;
                    } else {
                        notes.put(deptId, r.message());
                    }
                } catch (Exception e) {
                    notes.put(deptId, "补班异常：" + e.getMessage());
                }
            }
            if (seeded > 0) {
                log.info("开诊前补分诊班：{} 个科室", seeded);
            }
        }
        // ② 按补完的当班表登分诊岗，再把「哪些科有签到账号」列出来
        pool.attachOnDutyTriage(duty);
        Map<Long, String> accounts = new LinkedHashMap<>();
        for (BizSimProperties.Journey.Dept d : rosterDepts) {
            if (d == null || d.getId() == null) {
                continue;
            }
            com.cs.simlab.biz.journey.RoleSession tri = pool.triageFor(d.getId());
            if (tri != null) {
                accounts.put(d.getId(), tri.realName() + "@" + tri.deptId());
            }
        }
        // ③ 出清单，按清单收号源
        com.cs.simlab.biz.journey.OpdReadiness.Report rep = com.cs.simlab.biz.journey.OpdReadiness
                .check(today, rosterDepts, units, rooms, duty, accounts, notes);
        readinessStats = rep.toMap();
        // HIS 抖动时（登录全熔断）宁可不动号源，也不要把全院关停
        int half = Math.max(3, rep.total() / 2);
        if (rep.servable().size() >= half) {
            master.restrictDepts(rep.servable());
        } else {
            log.warn("可开诊科室只有 {} / {}，疑似 HIS 抖动，本轮不裁剪号源（保持原样继续跑）",
                    rep.servable().size(), rep.total());
        }
    }

    /**
     * 预约簿铺一轮（每天一次，后台线程跑）。
     *
     * <p>放在 init 之后而不是链路里：几百次建单会拖慢启动，而预约本来就发生在患者到院之前。
     * 一天只铺一次，跨天重铺时由 {@link #reinitForToday()} 重新触发。
     */
    private void seedAppointBook() {
        if (!props.getJourney().isAppointBook()) {
            return;
        }
        java.time.LocalDate today = java.time.LocalDate.now();
        if (today.equals(appointBookDay)) {
            return;
        }
        appointBookDay = today;
        com.cs.simlab.biz.journey.OpdAppointBook book = appointBook;
        if (book == null) {
            book = new com.cs.simlab.biz.journey.OpdAppointBook(props, http, patientPool, random);
            appointBook = book;
        }
        com.cs.simlab.biz.journey.OpdAppointBook target = book;
        com.cs.simlab.biz.journey.RoleSession registrar = pool.registrar();
        com.cs.simlab.biz.journey.RoleSession reader = pool.one("admin");
        java.util.List<BizSimProperties.Journey.Dept> depts = rosterDepts;
        int days = props.getJourney().getAppointDaysAhead();
        Thread.ofVirtual().name("sim-appoint-book").start(() -> {
            try {
                appointBookStats = target.seed(registrar, reader, depts, days);
            } catch (Exception e) {
                appointBookStats = Map.of("error", String.valueOf(e.getMessage()));
                log.warn("门诊预约簿铺底失败：{}", e.getMessage());
            }
        });
    }

    /** 重复预约号收口（一次性脏数据治理，开关 appointCleanup 开启才跑）。 */
    private void seedAppointCleanup() {
        if (!props.getJourney().isAppointCleanup()) {
            return;
        }
        com.cs.simlab.biz.journey.RoleSession registrar = pool.registrar();
        int days = props.getJourney().getAppointDaysAhead();
        Thread.ofVirtual().name("sim-appoint-cleanup").start(() -> {
            try {
                var service = new com.cs.simlab.biz.journey.AppointCleanupService(new JsonHttp(props.getBaseUrl()));
                appointCleanupStats = service.cleanup(registrar, days);
            } catch (Exception e) {
                appointCleanupStats = Map.of("error", String.valueOf(e.getMessage()));
                log.warn("重复预约号收口失败：{}", e.getMessage());
            }
        });
    }
    /**
     * 开诊前收口：把昨天及以前没走完的挂号单结转到终态。
     *
     * <p>HIS 的日终结转只在每天 00:10 挂一次定时（{@code DayEndSettleTrigger}），
     * 而开发机上的仿真与 HIS 每天早上才起——那个点没人跑，结转就一天天空着，
     * 于是「没到院的预约号」永远停在已挂号 + 待收费，越积越多。
     * 仿真进程一起来先把这批收掉（未签到判爽约、已签到未就诊判未就诊、一分未收的挂号费账单作废），
     * 再开始当天的门诊。
     *
     * <p>幂等：HIS 只处理「还留着遗留的日期」，已经结转过的日子不会重复动。
     * 同一个营业日只自动跑一次（{@code force=true} 供手工重跑）。
     */
    public synchronized Map<String, Object> dayEndSettle(boolean force) {
        java.time.LocalDate today = java.time.LocalDate.now();
        if (!force && today.equals(dayEndSettleDay) && !dayEndSettleStats.isEmpty()) {
            return dayEndSettleStats;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        RoleSession admin = pool == null ? null : pool.one("admin");
        if (admin == null) {
            out.put("state", "缺系统管理员会话，日终结转没跑");
            dayEndSettleStats = out;
            return out;
        }
        CallResult r = http.post("/appoint/dayEndSettle/run", admin.token(), "{\"dryRun\":false}");
        out.put("code", r.bizCode());
        out.put("message", r.message());
        if (r.bizCode() != 200) {
            out.put("state", "日终结转未成功：" + r.message());
            dayEndSettleStats = out;
            log.warn("日终结转未成功：{} {}", r.bizCode(), r.message());
            return out;
        }
        var data = r.data();
        if (data == null || data.isNull()) {
            out.put("state", "日终结转无返回明细：" + r.message());
            dayEndSettleStats = out;
            return out;
        }
        out.put("fromDate", data.path("fromDate").asText(""));
        out.put("toDate", data.path("toDate").asText(""));
        out.put("days", data.path("days").asInt(0));
        out.put("noShowCount", data.path("noShowCount").asLong(0));
        out.put("unvisitedCount", data.path("unvisitedCount").asLong(0));
        out.put("queueExpiredCount", data.path("queueExpiredCount").asLong(0));
        out.put("queueAlignedCount", data.path("queueAlignedCount").asLong(0));
        out.put("stuckConsultingCount", data.path("stuckConsultingCount").asLong(0));
        out.put("state", r.message());
        dayEndSettleDay = today;
        dayEndSettleStats = out;
        log.info("日终结转已收口 {}~{}（{} 天）：爽约 {}、未就诊 {}、队列失效 {}、队列对齐 {}",
                out.get("fromDate"), out.get("toDate"), out.get("days"),
                out.get("noShowCount"), out.get("unvisitedCount"),
                out.get("queueExpiredCount"), out.get("queueAlignedCount"));
        return out;
    }

    /** 日终结转最近一次结果（看板用）。 */
    public Map<String, Object> dayEndSettleStats() {
        return dayEndSettleStats;
    }

    /**
     * 预约到院台：把今天已约未到院的号抽一批进队列，供门诊链路接后半程。
     *
     * <p>{@code arrivalRate=0} 时整层关掉（退回「只约不来」的老样子，号全留给日终结转）。
     */
    public com.cs.simlab.biz.journey.AppointArrivalDesk arrivals() {
        if (props.getJourney().getArrivalRate() <= 0) {
            return null;
        }
        if (arrivalDesk == null) {
            synchronized (this) {
                if (arrivalDesk == null) {
                    arrivalDesk = new com.cs.simlab.biz.journey.AppointArrivalDesk(props, http, random);
                }
            }
        }
        return arrivalDesk;
    }

    /** 到院台空了就补拉一轮（当天已约未到院的号会被 HIS 实时改状态，中途不重拉）。 */
    private com.cs.simlab.biz.journey.AdoptedAppoint nextArrival() {
        com.cs.simlab.biz.journey.AppointArrivalDesk desk = arrivals();
        if (desk == null || pool == null) {
            return null;
        }
        if (desk.drained(java.time.LocalDate.now())) {
            RoleSession reader = pool.registrar() != null ? pool.registrar() : pool.one("admin");
            desk.refresh(reader);
        }
        return desk.poll();
    }

    /**
     * 跨天重铺：进程连续跑过夜时，昨天的号源池第二天一早全是「已过号段」，
     * 挂号会被 HIS 当过期号拒掉。这里在日期翻页后重建一次链路，顺带把当天排班铺出来
     * （refreshSlots 发现某科号源低于低水位会自动 ensureTodaySchedule）。
     */
    public synchronized void reinitForToday() {
        if (poolDate != null && poolDate.equals(java.time.LocalDate.now())) {
            return;
        }
        log.info("日期翻页（{} → {}），重铺当日排班与号源", poolDate, java.time.LocalDate.now());
        try {
            init(true);
        } catch (Exception e) {
            log.warn("跨天重铺失败：{}", e.getMessage());
        }
    }

    /**
     * 复诊池预载：从 HIS 拉一批既有患者档案进池。
     *
     * <p>不预载的话，池子只装本进程新建的患者（上限 200/天），一天最多 700 人次就到顶了，
     * 全院 200 个出诊单元的号源根本铺不满——看板上「很多医生有班没号」的直接原因就是这个。
     * 真实门诊靠的是存量患者反复就诊，所以进来先把存量取回来。
     */
    private void warmPatientPool() {
        int want = props.getJourney().getWarmPatientCount();
        if (want <= 0 || patientPool.size() >= Math.max(200, want / 2)) {
            return;
        }
        RoleSession reader = pool.one("admin");
        if (reader == null) {
            reader = pool.registrar();
        }
        if (reader == null) {
            log.warn("没有可读患者档案的岗位，复诊池只能靠新建患者慢慢攒");
            return;
        }
        int pageSize = 500;
        int pages = Math.min(12, Math.max(1, (int) Math.ceil(want / (double) pageSize)));
        java.util.List<com.cs.simlab.biz.journey.ReusedPatient> got = new ArrayList<>();
        for (int page = 1; page <= pages; page++) {
            var q = http.mapper().createObjectNode();
            q.put("pageNum", page);
            q.put("pageSize", pageSize);
            q.put("status", 1);
            CallResult r = http.post("/patient/listPage", reader.token(), q.toString());
            if (r.bizCode() != 200) {
                log.warn("预载患者档案失败（第 {} 页）：{} {}", page, r.bizCode(), r.message());
                break;
            }
            var rows = r.data().path("records");
            if (!rows.isArray() || rows.isEmpty()) {
                break;
            }
            for (var n : rows) {
                long id = n.path("id").asLong();
                if (id <= 0) {
                    continue;
                }
                got.add(new com.cs.simlab.biz.journey.ReusedPatient(id,
                        n.path("patientNo").asText(""), n.path("patientName").asText(""),
                        n.path("gender").asInt(1), Math.max(1, n.path("age").asInt(40)),
                        n.path("maritalStatus").asInt(1)));
            }
            if (rows.size() < pageSize) {
                break;
            }
        }
        int added = patientPool.seed(got);
        log.info("复诊池预载：HIS 取到 {} 份既有档案，入池 {} 位（池共 {} 位）",
                got.size(), added, patientPool.size());
    }

    /** 医生签名不可用时审方/发药/检验记账必然失败：没证书的先建密钥对，再统一提交 CA。 */    private void ensureDoctorCerts() {
        BizSimProperties.Journey cfg = props.getJourney();
        // CA 端由真实审核员/操作员账号完成审批与签发：CA 对外 API 没有 approve/issue，
        // 只提交申请的话单子永远停在 PENDING，证书不生效，审方/发药/检验记账全部 500。
        com.cs.simlab.biz.journey.CaApprover caApprover = cfg.isCaAutoApprove()
                ? new com.cs.simlab.biz.journey.CaApprover(cfg.getCaBaseUrl(),
                        cfg.getCaApprovers(), cfg.getCaOperator(), cfg.getCaIssueIntervalMs())
                : null;
        com.cs.simlab.biz.journey.CertSeeder seeder =
                new com.cs.simlab.biz.journey.CertSeeder(http, cfg.getSignPin(), caApprover);
        // 证书按「医生 × 科室」逐个办：多科室时 dept-id 不是全局的，签发给错科室会绑错岗位
        java.util.LinkedHashMap<String, Object[]> doctors = new java.util.LinkedHashMap<>();
        if (cfg.getDoctorId() != null && cfg.getDoctorId() > 0) {
            doctors.put(cfg.getDoctorId() + "@" + cfg.getDeptId(),
                    new Object[]{cfg.getDoctorId(), cfg.getDoctorName(), cfg.getDeptId(), cfg.getDeptName()});
        }
        for (BizSimProperties.Journey.Dept d : rosterDepts == null || rosterDepts.isEmpty() ? cfg.getDepts() : rosterDepts) {
            for (BizSimProperties.Journey.Clinic c : d.getClinics()) {
                if (c.getDoctorId() != null && c.getDoctorId() > 0) {
                    long deptId = c.getDeptId() != null ? c.getDeptId() : d.getId();
                    String deptName = c.getDeptName() != null && !c.getDeptName().isBlank() ? c.getDeptName() : d.getName();
                    doctors.putIfAbsent(c.getDoctorId() + "@" + deptId,
                            new Object[]{c.getDoctorId(), c.getDoctorName(), deptId, deptName});
                }
            }
        }
        if (cfg.getClinics() != null) {
            for (BizSimProperties.Journey.Clinic c : cfg.getClinics()) {
                if (c.getDoctorId() != null && c.getDoctorId() > 0) {
                    long deptId = c.getDeptId() != null ? c.getDeptId() : cfg.getDeptId();
                    doctors.putIfAbsent(c.getDoctorId() + "@" + deptId,
                            new Object[]{c.getDoctorId(), c.getDoctorName(), deptId,
                                    c.getDeptName() == null ? cfg.getDeptName() : c.getDeptName()});
                }
            }
        }
        for (Object[] d : doctors.values()) {
            long doctorId = (Long) d[0];
            String doctorName = (String) d[1];
            long deptId = (Long) d[2];
            String deptName = (String) d[3];
            seeder.ensureIssued(pool.one("itadmin"), doctorId, doctorName, deptId, deptName);
            // [封印 2026-11-29] 不再调用 /emr/signCert/changePin：PIN 已在库里统一为 246810，
            // 仿真只负责建证书/提交 CA，换 PIN 由库侧一次性处理。恢复时连同 CertSeeder 的开关一起改。
            // seeder.ensurePin(pool.doctorNamed(deptId, doctorName), cfg.getSignPin(), pinCandidates());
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
        // [封印 2026-11-29] 同上：技护岗位的证书也只建不换 PIN
        // seeder.ensurePin(staff, props.getJourney().getSignPin(), pinCandidates());
    }

    /** 换 PIN 时 HIS 认「本人当前 PIN」：先试系统初始口令，再试配置里的上一版。
     *  [封印 2026-11-29] 改 PIN 调用已停，本方法保留供恢复时使用。 */
    private java.util.List<String> pinCandidates() {
        java.util.List<String> out = new java.util.ArrayList<>();
        out.add("123456");
        String prev = props.getJourney().getPreviousSignPin();
        if (prev != null && !prev.isBlank()) {
            out.add(prev);
        }
        return out;
    }

    /**
     * 给一个人办医保：造新人 → 医保局端参保开户（开个账）→ HIS 建档带回费别/医保号。
     *
     * <p>只建档不挂号。人先「在医保系统里存在」，之后按门诊动线来挂号收费时，
     * HIS 出账走 2301，医保侧认得到这个人，才能扣个账、记统筹。
     */
    public synchronized Map<String, Object> enrollOnePerson() {
        init();
        RoleSession cashier = pool.one("cashier");
        if (cashier == null) {
            throw new IllegalStateException("收费员岗位未登录，先点一次「按门诊节奏运行」");
        }
        Persona persona = PersonaFactory.next();
        AllergyFactory.Profile allergy = AllergyFactory.of(persona);
        int age = java.time.Period.between(persona.birthDate(), java.time.LocalDate.now()).getYears();
        String insType = insurance.ensureInsured(persona.idCard(), persona.name(), persona.gender(), age, true);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("patientName", persona.name());
        out.put("idCard", persona.idCard().substring(0, 6) + "********"
                + persona.idCard().substring(persona.idCard().length() - 4));
        out.put("insuranceType", insType == null ? "自费" : insType);
        if (insType == null) {
            out.put("ok", false);
            out.put("message", "医保侧开户失败，本次未建档");
            return out;
        }

        com.fasterxml.jackson.databind.node.ObjectNode p = http.mapper().createObjectNode();
        p.put("patientName", persona.name());
        p.put("gender", persona.gender());
        p.put("idCard", persona.idCard());
        p.put("birthDate", persona.birthDate().toString());
        p.put("phone", persona.phone());
        p.put("address", persona.address());
        p.put("nation", "汉族");
        p.put("maritalStatus", persona.maritalStatus());
        p.put("bloodType", "");
        p.put("occupation", persona.occupation());
        p.put("cardType", "1");
        p.put("remark", PersonaFactory.SIM_PATIENT_REMARK);
        p.put("medicalInsuranceType", insType);
        p.put("medicalInsuranceNo", persona.idCard());
        com.cs.simlab.common.http.CallResult r = http.post("/patient/patientUpsert", cashier.token(), p.toString());
        if (r.bizCode() == 200) {
            AllergyWriter.write(http, pool.one("nurse"), r.data().path("id").asLong(), allergy);
        }
        out.put("ok", r.bizCode() == 200);
        out.put("patientNo", r.data().path("patientNo").asText(""));
        out.put("message", r.bizCode() == 200 ? "参保开户并已建档" : r.message());
        return out;
    }

    /** 医保参保开户看板：开户计数、险种分布、个账合计、最近开户明细。 */
    public Map<String, Object> insuranceBoard() {
        return insurance.board();
    }

    public synchronized Map<String, Object> once() {
        init();
        attempted.increment();
        // 单次跑与常驻同一个口径：优先从患者池取个老患者复诊，池空才建档。
        com.cs.simlab.biz.journey.ReusedPatient reuse =
                random.nextDouble() < props.getJourney().getReuseRatio()
                        ? patientPool.next(random, LocalDate.now(),
                                props.getJourney().getMaxVisitsPerPatientPerDay()) : null;
        JourneyRunner.Trace t = reuse != null
                ? runner.run(reuse, true, random.nextBoolean())
                : runner.run(true, random.nextBoolean());
        rememberPatient(t, reuse == null);
        account(t);
        persistTrace(t);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("success", t.success());
        m.put("failedStep", t.failedStep());
        m.put("failedReason", t.failedReason());
        m.put("reused", reuse != null);
        m.put("poolSize", patientPool.size());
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

    /**
     * 病案域造数：归档核验 → 编码任务池 → 统计上报 → 急诊交班，按病案室/统计员/急诊医生岗位走真实接口。
     */
    public synchronized Map<String, Object> archive() {
        init();
        com.cs.simlab.biz.config.BizSimProperties.Archive cfg = props.getArchive();
        // 住院病案归档要「经治医师补录 + 病案室归档」两处签名，两边都得先有 CA 证书
        com.cs.simlab.biz.config.BizSimProperties.Journey jcfg = props.getJourney();
        com.cs.simlab.biz.journey.CaApprover caApprover = jcfg.isCaAutoApprove()
                ? new com.cs.simlab.biz.journey.CaApprover(jcfg.getCaBaseUrl(),
                        jcfg.getCaApprovers(), jcfg.getCaOperator(), jcfg.getCaIssueIntervalMs())
                : null;
        com.cs.simlab.biz.journey.CertSeeder seeder =
                new com.cs.simlab.biz.journey.CertSeeder(http, jcfg.getSignPin(), caApprover);
        ArchiveScenarios scenarios = new ArchiveScenarios(http, pool,
                cfg.getArchivePerRound(), cfg.getCodeTaskPerRound(), seeder, jcfg.getSignPin());
        Map<String, Object> rounds = scenarios.runAll();
        int ok = 0;
        int total = 0;
        for (Object v : rounds.values()) {
            if (v instanceof java.util.List<?> list) {
                for (Object o : list) {
                    if (o instanceof Map<?, ?> m) {
                        total++;
                        if (Boolean.TRUE.equals(m.get("ok"))) {
                            ok++;
                        }
                    }
                }
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("total", total);
        m.put("ok", ok);
        m.put("sections", rounds);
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

    /** 财务结算域：记账/红冲、中途与出院结算、退费申请、发票、财务日结。 */
    public synchronized Map<String, Object> settlement() {
        init();
        com.cs.simlab.biz.journey.EdgeScenarios base =
                new com.cs.simlab.biz.journey.EdgeScenarios(props, http, master, pool, runner);
        com.cs.simlab.biz.journey.SettlementScenarios settle =
                new com.cs.simlab.biz.journey.SettlementScenarios(props, http, pool, base);
        return collectPack("SETTLEMENT", "住院财务结算跑批", settle.runAll());
    }

    /** DRG/DIP：分组模拟、按病种付费结算、特例单议申诉。 */
    public synchronized Map<String, Object> medpay() {
        init();
        com.cs.simlab.biz.journey.EdgeScenarios base =
                new com.cs.simlab.biz.journey.EdgeScenarios(props, http, master, pool, runner);
        com.cs.simlab.biz.journey.SettlementScenarios settle =
                new com.cs.simlab.biz.journey.SettlementScenarios(props, http, pool, base);
        return collectPack("MEDPAY", "DRG/DIP 结算跑批", settle.runDrg());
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

    /** 住院域：重复入院、床位重复分配、未结算出院、倒填出院时间、跨病区换床、出院释放床位。 */
    public synchronized Map<String, Object> inpatientEdge() {
        init();
        com.cs.simlab.biz.journey.EdgeScenarios base =
                new com.cs.simlab.biz.journey.EdgeScenarios(props, http, master, pool, runner);
        com.cs.simlab.biz.journey.InpatientEdgeScenarios inpatient =
                new com.cs.simlab.biz.journey.InpatientEdgeScenarios(http, pool, base);
        return collect(inpatient.runAll());
    }

    /**
     * 住院一日：一位患者从入院到出院，按护士班次把在院期间的事做一遍——
     * 医生开医嘱、护士校对、护理评估（Braden/Morse/NRS/Caprini/管路）、
     * 三测单与护理记录单、医嘱执行计费、结算出院。
     *
     * <p>count 是同日入院患者数（默认 1）：一个病区一天来几个新病人就是这个场景的常态，
     * 每位患者走同一套链路、各自出院释放床位，串行跑避免抢同一张床。
     */
    public synchronized Map<String, Object> inpatientDay(int count) {
        return inpatientDay(count, 0, null, null);
    }

    /**
     * 住院链路：按病种住院天数造满整段在院数据，出院由 HIS 判定（见 {@code runRealistic}）。
     *
     * <p>count 是同日入院患者数（默认 1）；losDays 为 0 时按病种区间抽样；
     * icdCode 决定评估时匹配哪套标准项（J18 肺炎 / I50 心衰 / S72 髋部骨折）。
     */
    public synchronized Map<String, Object> inpatientDay(int count, int losDays, String icdCode,
                                                         String diagnosisName) {
        init();
        int n = Math.max(1, Math.min(count, 10));
        com.cs.simlab.biz.config.BizSimProperties.Journey cfg = props.getJourney();
        com.cs.simlab.biz.journey.CaApprover caApprover = cfg.isCaAutoApprove()
                ? new com.cs.simlab.biz.journey.CaApprover(cfg.getCaBaseUrl(),
                        cfg.getCaApprovers(), cfg.getCaOperator(), cfg.getCaIssueIntervalMs())
                : null;
        com.cs.simlab.biz.journey.CertSeeder seeder =
                new com.cs.simlab.biz.journey.CertSeeder(http, cfg.getSignPin(), caApprover);
        com.cs.simlab.biz.journey.InpatientDayScenarios day =
                new com.cs.simlab.biz.journey.InpatientDayScenarios(http, pool, seeder, cfg.getSignPin(), insurance, props);

        java.util.List<Map<String, Object>> runs = new ArrayList<>();
        int ok = 0;
        int assess = 0;
        int records = 0;
        int execs = 0;
        for (int i = 0; i < n; i++) {
            Map<String, Object> one = day.runRealistic(losDays, icdCode, diagnosisName);
            runs.add(one);
            if (Boolean.TRUE.equals(one.get("success"))) {
                ok++;
            }
            assess += intOf(one.get("assessmentCount"));
            records += intOf(one.get("nursingRecordCount"));
            execs += intOf(one.get("execCount"));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", n);
        out.put("successCount", ok);
        out.put("totalAssessment", assess);
        out.put("totalNursingRecord", records);
        out.put("totalExec", execs);
        out.put("runs", runs);
        // 单例跑时保持原来的扁平结构，调用方不用区分两套字段
        if (n == 1) {
            out.putAll(runs.get(0));
        }
        return out;
    }

    private static int intOf(Object v) {
        return v instanceof Number num ? num.intValue() : 0;
    }

    /**
     * 员工离职全流程：建医生档案 → CA 签发证书 → 办理离职 → 停账号 / 吊销证书 / 医务科备案。
     * 每一步都走真实接口，人事岗位用 10045（医务调配员，持 org:employee:add）。
     */
    public synchronized Map<String, Object> employeeLeave() {
        init();
        BizSimProperties.Journey cfg = props.getJourney();
        com.cs.simlab.biz.journey.CaApprover caApprover = cfg.isCaAutoApprove()
                ? new com.cs.simlab.biz.journey.CaApprover(cfg.getCaBaseUrl(),
                        cfg.getCaApprovers(), cfg.getCaOperator(), cfg.getCaIssueIntervalMs())
                : null;
        com.cs.simlab.biz.journey.CertSeeder seeder =
                new com.cs.simlab.biz.journey.CertSeeder(http, cfg.getSignPin(), caApprover);
        return new com.cs.simlab.biz.journey.HrLifecycleScenarios(props, http, pool, seeder).leaveFlow();
    }

    /** 可走的闭环清单：id、名称、行业口径出处、节点数。 */
    public synchronized Map<String, Object> loops() {
        init();
        java.util.List<Map<String, Object>> rows = new ArrayList<>();
        for (LoopSpec spec : loopSpecs()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", spec.id());
            m.put("name", spec.name());
            m.put("ref", spec.ref());
            m.put("nodes", spec.nodes().size());
            m.put("gaps", spec.nodes().stream().filter(LoopSpec.LoopNode::isGap).count());
            rows.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", rows.size());
        out.put("loops", rows);
        return out;
    }

    /** 走一条闭环：逐节点返回 OK / EXPECTED / GAP / SEED / SKIP / BLOCKED / FAIL。 */
    public synchronized Map<String, Object> loop(String code) {
        init();
        LoopSpec spec = loopSpecs().stream()
                .filter(s -> s.id().equals(code))
                .findFirst()
                .orElse(null);
        if (spec == null) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("code", 404);
            out.put("message", "没有这条闭环：" + code + "，先看 /api/sim/loop/list");
            return out;
        }
        com.cs.simlab.biz.journey.EdgeScenarios base =
                new com.cs.simlab.biz.journey.EdgeScenarios(props, http, master, pool, runner);
        LoopWalker walker = new LoopWalker(props, http, pool, base);
        return walker.walk(spec);
    }

    private java.util.List<LoopSpec> loopSpecs() {
        if (loops == null) {
            String dir = props.getLoopDir();
            Path path = dir == null || dir.isBlank() ? null : Paths.get(dir);
            try {
                loops = LoopLoader.load(path, "classpath*:loops/*.yaml");
                log.info("闭环定义已加载：{} 条（{}）", loops.size(),
                        loops.stream().map(LoopSpec::id).toList());
            } catch (Exception e) {
                log.warn("闭环定义加载失败：{}", e.getMessage());
                loops = java.util.List.of();
            }
        }
        return loops;
    }

    private Map<String, Object> collect(java.util.List<Map<String, Object>> results) {        int failed = 0;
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
     * 场景包跑批留痕：整包一条实例，每条用例一个环节。
     * 财务/DRG 这类一次性跑批不走门诊链路，没有这一步的话观察台里根本看不到它们跑过。
     */
    private Map<String, Object> collectPack(String bizType, String title,
                                            java.util.List<Map<String, Object>> results) {
        Map<String, Object> m = collect(results);
        if (persist == null) {
            return m;
        }
        try {
            int failed = (int) m.get("failed");
            Long instanceId = persist.startInstance(new SimPersistService.InstanceCreate(
                    bizType, title, null, null, null, null, null, null,
                    "跑批", null, bizType + ":" + System.currentTimeMillis(), null));
            java.util.List<SimPersistService.StepRecord> steps = new ArrayList<>();
            for (Map<String, Object> r : results) {
                boolean ok = Boolean.TRUE.equals(r.get("pass"));
                long ms = r.get("costMs") instanceof Number n ? n.longValue() : 0L;
                steps.add(new SimPersistService.StepRecord(
                        String.valueOf(r.get("name")), null, null, null, null,
                        ok, ms, String.valueOf(r.get("detail"))));
            }
            persist.appendSteps(instanceId, steps);
            persist.finishInstance(instanceId, failed == 0 ? "SUCCESS" : "ABORTED",
                    "跑批", failed == 0 ? null : failed + " 条未通过", null, null);
            persist.bumpDaily(bizType, "total", 1, null);
            persist.bumpDaily(bizType, failed == 0 ? "ok" : "bizError", 1, null);
        } catch (Exception e) {
            log.warn("[simlab-persist] {} 跑批留痕失败: {}", bizType, e.getMessage());
        }
        return m;
    }

    public synchronized Map<String, Object> start(String mode, int concurrency, int minutes) {
        if (running) {
            throw new IllegalStateException("链路仿真已在运行，先停止");
        }
        init();
        // 上次 init 时 HIS 正好在重启，岗位池是空的：这次重建，否则号源池永远 0
        // （表现就是「门诊怎么点都不开工」，其实是 HIS 还没起来，造数端一直在重试）
        if (pool == null || pool.snapshot().isEmpty()) {
            init(true);
        }
        if (master.slotCount() == 0) {
            throw new IllegalStateException("当天没有可用号源，补号失败：检查 journey.dept-id/doctor-id/room-id");
        }
        this.mode = "pipeline".equalsIgnoreCase(mode) ? "pipeline" : "journey";
        resetCounters();
        startedAt = Instant.now();
        running = true;
        workers = Executors.newVirtualThreadPerTaskExecutor();
        long deadline = minutes <= 0 ? Long.MAX_VALUE : System.currentTimeMillis() + minutes * 60_000L;
        int n = matchedConcurrency(concurrency);
        for (int i = 0; i < n; i++) {
            // 真实节奏下不管并发多少，患者都是一个人在院里慢走，不是连点；
            // 并发只代表「同时在院的人数」，吞吐 = 并发 / 平均在院时长。
            final int idx = i;
            final int total = n;
            workers.submit(() -> {
                // 开门诊不是一瞬间满号：患者到院时间是错开的，第一个小时内陆续来，
                // 否则 42 个虚拟患者同一秒全在建卡窗口，照样是一屏弹框。
                // 并发越大错峰越短，否则 140 个循环按 20 秒错峰要 45 分钟才铺满。
                if (props.getJourney().isRealistic() && total > 1) {
                    sleep(Math.max(2_000L, 60_000L / total) * idx + random.nextInt(4_000));
                }
                loop(deadline, total <= 1 || props.getJourney().isRealistic());
            });
        }
        log.info("门诊链路仿真启动：mode={} concurrency={} minutes={}（{}）", this.mode, n, minutes,
                n <= 1 ? "门诊节奏" : "压测档");
        return status();
    }

    /**
     * 并发按当天排班的目标号量倒推：目标号量 ÷ 单个循环一天能走的患者数。
     *
     * <p>写死 42 个循环时，一天只能跑出 500-1000 人次，而全院当天 200 个出诊单元的目标号量是 3000+，
     * 于是看板上必然是「大部分医生有班、却没几个号」——不是分配不均，是人次根本不够摊。
     * 用户明确要求「至少用一半、每个医生 10-20 个号」，那就得按号量配人。
     */
    private int matchedConcurrency(int requested) {
        int n = Math.max(1, requested);
        BizSimProperties.Journey cfg = props.getJourney();
        if (!cfg.isAutoMatchLoad() || master == null) {
            return n;
        }
        int quota = master.boardQuota();
        if (quota <= 0) {
            return n;
        }
        int need = (int) Math.ceil(quota / (double) Math.max(1, cfg.getPerWorkerDaily()));
        int want = Math.max(1, Math.min(Math.max(1, cfg.getMaxAutoConcurrency()), need));
        if (want != n) {
            log.info("门诊量按当日目标号量配并发：目标 {} 个号 ÷ 每循环 {} 条/天 → 需要 {} 个循环（原请求 {}）",
                    quota, cfg.getPerWorkerDaily(), want, n);
        }
        return Math.max(n, want);
    }

    private void loop(long deadline, boolean paced) {        while (running && System.currentTimeMillis() < deadline) {
            if (props.getJourney().isRealistic() && poolDate != null
                    && !poolDate.equals(java.time.LocalDate.now())) {
                reinitForToday();
            }
            if (paced && !inBusinessHours()) {
                log.info("当前不在门诊时段 {}-{}，等待下一个门诊时段",
                        props.getJourney().getBusinessStart(), props.getJourney().getBusinessEnd());
                sleep(600_000L);
                continue;
            }
            attempted.increment();
            // 预约到院优先：当天提前约好的号先接上（预约 → 到院 → 缴费 → 签到 → 分诊 → 接诊 → 结诊 → 发药）。
            // 预约簿铺的号如果没有这一环消费，看板上就全是「约了不来」的待收费号，只能靠日终结转判爽约。
            com.cs.simlab.biz.journey.AdoptedAppoint arrival = null;
            try {
                arrival = nextArrival();
            } catch (Exception e) {
                log.warn("取当天预约号失败：{}", e.getMessage());
            }
            // 优先复诊：池里取出一个老患者直接挂号，不再为他建一次档。
            // 只有池空（比如进程刚重启）或概率落在新建档位时才建档，并受当日配额约束。
            com.cs.simlab.biz.journey.ReusedPatient reuse = arrival != null ? null
                    : random.nextDouble() < props.getJourney().getReuseRatio()
                    ? patientPool.next(random, LocalDate.now(),
                            props.getJourney().getMaxVisitsPerPatientPerDay()) : null;
            JourneyRunner.Trace t;
            try {
                if (arrival != null) {
                    // 到院即落一条在途实例：一条门诊链路要走十几分钟，等收口才落库的话
                    // 看板上永远是「约了不来、待收费不动」。先把人挂出来，收口时同一幂等键直接改终态。
                    persistArrivalStart(arrival);
                    t = runner.run(arrival, true, random.nextBoolean());
                } else if (reuse != null) {
                    t = runner.run(reuse, true, random.nextBoolean());
                } else {
                    if (!allowNewPatient()) {
                        // 池子空、当天新建额度也用完：宁可空转等复诊，也不为凑指标再建空壳档案
                        log.info("当日新建患者已达上限 {}，等待可复诊患者回流", props.getJourney().getNewPatientDailyCap());
                        sleep(30_000L);
                        continue;
                    }
                    t = runner.run(true, random.nextBoolean());
                }
            } catch (Exception e) {
                pushFailure("异常", e.getMessage());
                sleep(1000);
                continue;
            }
            // 预约到院的患者档案本来就在 HIS 里，不能算「本进程新建」
            rememberPatient(t, arrival == null && reuse == null);
            account(t);
            persistTrace(t);
            // 真实节奏下：这一位刚走，下一位才来，间隔就是「上一位离院到下一个患者到院」的随机抖动；
            // 关掉真实节奏则是压测档，用连点式的短间隔（那是压测，不是门诊）。
            long gap;
            if (props.getJourney().isRealistic()) {
                // 「上一位离院到下一个患者到院」的抖动。并发已经是同时在院人数，
                // 间隔再留 20-80 秒＝每线程一小时只跑 40 位，当天预约号根本消化不完。
                gap = 8_000L + random.nextInt(12_000);
            } else if (paced) {
                gap = nextPaceMillis();
            } else {
                gap = 800 + random.nextInt(1200);
            }
            sleep(gap);
        }
        if (System.currentTimeMillis() >= deadline) {
            stop();
        }
    }

    /**
     * 跑完入池：新建的按配额记账，复用的原样留着。
     *
     * <p>只要患者档案落成了就进池——哪怕这一轮中途断在某站，
     * 档案还在 HIS 里，下一轮正好从复诊接着用，不会变成「建完就扔」。
     */
    private void rememberPatient(JourneyRunner.Trace t, boolean created) {
        if (t == null || t.session() == null || t.session().patientId <= 0) {
            return;
        }
        var s = t.session();
        if (created) {
            newPatientToday.incrementAndGet();
        }
        patientPool.offer(new com.cs.simlab.biz.journey.ReusedPatient(
                s.patientId, s.patientNo, s.patientName, s.gender, s.age, s.maritalStatus));
    }

    /** 当日还能不能再新建患者：跨天自动归零，上限 ≤0 表示不限。 */
    private boolean allowNewPatient() {
        LocalDate today = LocalDate.now();
        if (!today.equals(newPatientDate)) {
            newPatientDate = today;
            newPatientToday.set(0);
        }
        int cap = props.getJourney().getNewPatientDailyCap();
        return cap <= 0 || newPatientToday.get() < cap;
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

    /**
     * 一条门诊链路跑完后留痕：实例 + 环节明细 + 当日漏斗聚合。
     * 留痕库异常只记 warn，不回滚仿真结果。
     */
    private void persistTrace(JourneyRunner.Trace t) {
        if (persist == null || t == null || t.session() == null) {
            return;
        }
        try {
            VisitSession s = t.session();
            String idem = "OUTPATIENT:" + (s.idCard != null ? s.idCard : s.patientName) + ":" + s.registId;
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("patientNo", s.patientNo);
            detail.put("billId", s.billId);
            detail.put("queueId", s.queueId);
            detail.put("recordId", s.recordId);
            detail.put("prescriptionId", s.prescriptionId);
            detail.put("laboratoryRecordId", s.laboratoryRecordId);
            detail.put("executionId", s.executionId);
            String detailJson = http.mapper().writeValueAsString(detail);

            Long instanceId = persist.startInstance(new SimPersistService.InstanceCreate(
                    "OUTPATIENT", s.patientName, s.patientId, s.patientName,
                    s.deptId, s.deptName, s.doctorName, String.valueOf(s.registId),
                    s.stage, null, idem, detailJson));

            List<SimPersistService.StepRecord> steps = new ArrayList<>();
            long totalMs = 0;
            for (JourneyRunner.StepTrace st : t.steps()) {
                steps.add(new SimPersistService.StepRecord(st.step(), null, null, null,
                        st.code(), st.ok(), st.ms(), st.message()));
                totalMs += st.ms();
            }
            persist.appendSteps(instanceId, steps);
            persist.finishInstance(instanceId, t.success() ? "SUCCESS" : "ABORTED",
                    s.stage, t.failedReason(), (int) (totalMs / 1000), detailJson);
            persist.bumpDaily("OUTPATIENT", "total", 1, null);
            persist.bumpDaily("OUTPATIENT", t.success() ? "ok" : "bizError", 1, null);
        } catch (Exception e) {
            log.warn("[simlab-persist] 门诊实例留痕失败: {}", e.getMessage());
        }
    }

    /**
     * 预约患者到院先落一条 RUNNING 实例。
     *
     * <p>幂等键与 {@link #persistTrace} 完全一致（患者 + 挂号号），所以收口时 startInstance 命中在途行、
     * 直接改终态，不会多出一行；预约号当天只消费一次，也不会被第二个线程重复落库。
     */
    private void persistArrivalStart(com.cs.simlab.biz.journey.AdoptedAppoint a) {
        if (persist == null || a == null) {
            return;
        }
        try {
            String idem = "OUTPATIENT:" + a.patientName() + ":" + a.registId();
            persist.startInstance(new SimPersistService.InstanceCreate(
                    "OUTPATIENT", a.patientName(), a.patientId(), a.patientName(),
                    a.deptId(), a.deptName(), a.doctorName(), String.valueOf(a.registId()),
                    "缴费", "缴挂号费", idem, "{}"));
        } catch (Exception e) {
            log.warn("[simlab-persist] 在途实例落库失败: {}", e.getMessage());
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

    // ───────── 设备换机：电量耗尽 → 临床申请 → 护士长审批 → 设备科发放 → 旧机送充电 ─────────

    /**
     * 走一遍真实的换泵动线，全部用岗位 token 调 HIS 接口，不碰数据库。
     * 发放成功后仿真器做两件事：旧泵截流进充电桩、新泵按同一速率/余量继续输——
     * 这才叫"真的有人来换了台泵"，而不是台账上改了个编号。
     *
     * @param pumpId 指定换哪台泵；空则挑电量最低的在用泵
     * @param battery 演示时先把这台泵的电量压到该值（空则不压）
     */
    public Map<String, Object> swapDevice(String pumpId, Double battery) {
        init();
        List<Map<String, Object>> steps = new ArrayList<>();
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            RoleSession nurse = pool.one("assetnurse");
            RoleSession head = pool.one("headnurse");
            RoleSession asset = pool.one("asset");
            if (nurse == null) {
                throw new IllegalStateException("缺岗位：assetnurse（病区护士，需 asset:deviceRental:apply）");
            }
            if (head == null) {
                throw new IllegalStateException("缺岗位：headnurse（护士长，需 asset:deviceRental:approve）");
            }
            if (asset == null) {
                throw new IllegalStateException("缺岗位：asset（设备科，需 asset:deviceRental:issue）");
            }

            // 1. 找一台在用输液泵（HIS 绑定 + 仿真器运行时都有的那种）
            List<Map<String, Object>> binds = activeInfusionBinds(nurse);
            Map<String, Object> targetBind = null;
            double lowest = Double.MAX_VALUE;
            for (Map<String, Object> b : binds) {
                String no = str(b.get("deviceNo"));
                if (!(devices.find(no) instanceof InfusionDevice)) {
                    continue;
                }
                if (pumpId != null) {
                    if (pumpId.equals(no)) {
                        targetBind = b;
                        break;
                    }
                    continue;
                }
                double pct = batteryOf(no);
                if (pct < lowest) {
                    lowest = pct;
                    targetBind = b;
                }
            }
            if (targetBind == null) {
                throw new IllegalStateException("没有可换的输液泵：HIS 在用绑定与仿真器设备对不上，或泵未在院");
            }
            String oldNo = str(targetBind.get("deviceNo"));
            String bedNo = str(targetBind.get("bedNo"));
            String admissionId = str(targetBind.get("admissionId"));
            String wardId = str(targetBind.get("wardId"));

            // 2. 输液泵是插电款：先拔掉市电（转运/插座松脱/停电），后备电池才开始放；
            //    再把电量压到演示阈值（默认 15%），HIS 侧立刻能看到低电告警
            devices.unplug(oldNo, "床旁市电断开（转运/插座松脱），转后备电池供电");
            double pct = battery == null ? 15 : Math.max(1, Math.min(99, battery));
            devices.forceBattery(oldNo, pct);
            steps.add(step("拔电源 · 后备电池临界", true,
                    oldNo + " 市电断开，电池 " + (int) pct + "%（" + devices.find(oldNo).snapshot().get("state") + "），已上报 BATTERY_LOW"));

            // 3. 共享池目录：挑"输液泵"
            CallResult catalog = http.get("/iot/deviceRental/catalog", nurse.token());
            long equipmentId = 0;
            String equipmentName = "";
            if (catalog.data() != null && catalog.data().isArray()) {
                // 优先「输液泵（共享池）」这条台账；EQ060「输液泵」下面挂的是资产标签 ASSET-01，
                // 按编号升序会先选中标签，发出去的就不是泵
                for (var n : catalog.data()) {
                    String name = n.path("equipmentName").asText("");
                    if (name.contains("共享池") && name.contains("输液泵")) {
                        equipmentId = n.path("id").asLong(0);
                        equipmentName = name;
                        break;
                    }
                }
                if (equipmentId == 0) {
                    for (var n : catalog.data()) {
                        String name = n.path("equipmentName").asText("");
                        if (name.contains("输液泵")) {
                            equipmentId = n.path("id").asLong(0);
                            equipmentName = name;
                            break;
                        }
                    }
                }
            }
            if (equipmentId == 0) {
                throw new IllegalStateException("共享池里没有「输液泵」：" + catalog.body());
            }
            int available = -1;
            for (var n : catalog.data()) {
                if (n.path("id").asLong(0) == equipmentId) {
                    available = n.path("availableCount").asInt(-1);
                }
            }
            steps.add(step("共享池可借数", true, equipmentName + " 可借 " + available + " 台"));

            // 4. 病区护士发起借用申请
            Map<String, Object> createBody = new LinkedHashMap<>();
            createBody.put("admissionId", admissionId);
            createBody.put("bedNo", bedNo);
            createBody.put("wardId", wardId);
            createBody.put("purpose", "输液泵电量耗尽换机（" + oldNo + " 电量 " + (int) pct + "%）");
            createBody.put("urgency", 2);
            createBody.put("deliveryPlace", "心血管内科护士站");
            createBody.put("remark", "仿真换机：旧泵送充电桩");
            createBody.put("items", List.of(Map.of("equipmentId", equipmentId)));
            CallResult created = http.post("/iot/deviceRental/create", nurse.token(),
                    http.mapper().writeValueAsString(createBody));
            if (created.bizCode() != 200) {
                throw new IllegalStateException("发起借用申请失败：" + created.body());
            }
            String orderId = created.data().asText();
            steps.add(step("病区护士发起申请", true, "单号已生成，id=" + orderId));

            // 5. 护士长审批
            CallResult approved = http.post("/iot/deviceRental/approve", head.token(),
                    "{\"id\":" + orderId + ",\"approved\":true,\"remark\":\"同意换机，优先调拨满电备用泵\"}");
            if (approved.bizCode() != 200) {
                throw new IllegalStateException("审批失败：" + approved.body());
            }
            steps.add(step("护士长审批", true, head.realName()));

            // 6. 设备科发放（HIS 同时把新泵绑给该患者；换机规则会解掉旧泵）
            CallResult issued = http.post("/iot/deviceRental/issue", asset.token(),
                    "{\"id\":" + orderId + "}");
            if (issued.bizCode() != 200) {
                throw new IllegalStateException("设备科发放失败：" + issued.body());
            }
            steps.add(step("设备科发放", true, asset.realName()));

            CallResult detail = http.get("/iot/deviceRental/getDetailById?id=" + orderId, asset.token());
            String newNo = detail.data() == null ? ""
                    : detail.data().path("items").path(0).path("deviceNo").asText("");
            if (newNo.isBlank()) {
                throw new IllegalStateException("发放后没拿到设备编号：" + detail.body());
            }

            // 7. 仿真器跟上：旧泵拔管进充电桩，新泵接管继续输
            double rate = 45, remaining = 300;
            if (devices.find(oldNo) instanceof InfusionDevice oldPump) {
                rate = Math.max(1, oldPump.rateValue());
                remaining = Math.max(1, oldPump.remainingValue());
            }
            devices.swapOutInfusion(oldNo, "电量低换机，拔管下机送设备科");
            devices.adoptInfusion(newNo, bedNo, rate, remaining);
            steps.add(step("旧机下机 / 新机接管", true,
                    oldNo + " → IDLE（设备科插电待用）；" + newNo + " 在 " + bedNo + " 以 " + (int) rate + " ml/h 续输"));

            out.put("ok", true);
            out.put("orderId", orderId);
            out.put("oldPump", oldNo);
            out.put("newPump", newNo);
            out.put("bedNo", bedNo);
            out.put("admissionId", admissionId);
            out.put("steps", steps);
            return out;
        } catch (Exception e) {
            out.put("ok", false);
            out.put("message", e.getMessage());
            out.put("steps", steps);
            log.warn("换机动线失败：{}", e.getMessage());
            return out;
        }
    }

    /** HIS 侧当前在用的输液泵绑定（病区护士视角）。 */
    public List<Map<String, Object>> activeInfusionBinds(RoleSession session) {
        CallResult r = http.post("/iot/bind/listActiveBinds", session.token(), "{\"deviceType\":\"infusion\"}");
        List<Map<String, Object>> list = new ArrayList<>();
        if (r.bizCode() != 200 || r.data() == null || !r.data().isArray()) {
            return list;
        }
        for (var n : r.data()) {
            Map<String, Object> row = http.mapper().convertValue(n, Map.class);
            list.add(row);
        }
        return list;
    }

    private double batteryOf(String deviceNo) {
        var d = devices.find(deviceNo);
        return d == null || d.batteryPct() == null ? -1 : d.batteryPct();
    }

    private Map<String, Object> step(String name, boolean ok, String detail) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("step", name);
        row.put("ok", ok);
        row.put("detail", detail);
        return row;
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    /**
     * 绑定巡检：HIS 里「在用绑定」是唯一事实，仿真器只跟着它走——
     * 新绑上患者的泵上电开输（不管运行时是不是早就按台账建好了，都要重新上岗），
     * 没有挂在任何患者身上的泵一律下机待命，不在共享池里空转出数。
     * 10 秒一轮，按编号 diff，不依赖业务单据。
     *
     * <p>读绑定用设备科（全院数据范围）的会话：病区护士是本科室数据范围，
     * 只看得到本科室的绑定，拿它做全院对账会把别科患者的在用泵误判为没人领。
     */
    public synchronized Map<String, Object> syncBindings() {
        if (devices == null || !devices.isProducer()) {
            return Map.of("skipped", "设备侧未启用");
        }
        try {
            if (pool == null) {
                init();
            }
            RoleSession reader = pool.one("asset");
            if (reader == null) {
                reader = pool.one("admin");
            }
            if (reader == null) {
                reader = pool.one("assetnurse");
            }
            if (reader == null) {
                return Map.of("skipped", "没有可用岗位读取绑定");
            }
            List<Map<String, Object>> binds = fetchActiveInfusionBinds(reader);
            if (binds == null) {
                // 读不到绑定（HIS 重启/网络抖动）时不能当成"没人绑"去停机，本轮跳过
                return Map.of("skipped", "读取 HIS 在用绑定失败");
            }
            java.util.Set<String> now = new java.util.LinkedHashSet<>();
            Map<String, String> beds = new LinkedHashMap<>();
            for (Map<String, Object> b : binds) {
                String no = str(b.get("deviceNo"));
                if (no.isBlank()) {
                    continue;
                }
                now.add(no);
                beds.putIfAbsent(no, str(b.get("bedNo")));
            }
            Map<String, Object> result = new LinkedHashMap<>();
            List<String> adopted = new ArrayList<>();
            for (String no : now) {
                if (boundDevices.contains(no)) {
                    continue;
                }
                // adoptInfusion 对已有运行时会重新上岗（recommission）：闲着/下机过的泵要清掉 retired 才出数
                if (devices.adoptInfusion(no, beds.getOrDefault(no, ""), 45, 300) != null) {
                    adopted.add(no);
                }
            }
            List<String> retired = new ArrayList<>();
            for (DeviceRuntime d : devices.runtimes()) {
                if (d.getType() == null || !"infusion".equals(d.getType())) {
                    continue;
                }
                String no = d.getId();
                if (now.contains(no) || d.isRetired()) {
                    continue;
                }
                if (devices.swapOutInfusion(no, "共享池待用（未绑定患者），下机待命")) {
                    retired.add(no);
                }
            }
            boundDevices.clear();
            boundDevices.addAll(now);
            if (!adopted.isEmpty() || !retired.isEmpty()) {
                log.info("换绑同步：新上岗 {}，下机 {}", adopted, retired);
            }
            result.put("bound", now);
            result.put("adopted", adopted);
            result.put("retired", retired);
            return result;
        } catch (Exception e) {
            log.warn("绑定同步失败：{}", e.getMessage());
            return Map.of("error", String.valueOf(e.getMessage()));
        }
    }

    /** 读 HIS 在用输液泵绑定（全院口径）；接口不通返回 null，调用方据此跳过本轮而不是当成空集合。 */
    private List<Map<String, Object>> fetchActiveInfusionBinds(RoleSession session) {
        CallResult r = http.post("/iot/bind/listActiveBinds", session.token(), "{\"deviceType\":\"infusion\"}");
        if (r.bizCode() != 200 || r.data() == null || !r.data().isArray()) {
            return null;
        }
        List<Map<String, Object>> list = new ArrayList<>();
        for (var n : r.data()) {
            Map<String, Object> row = http.mapper().convertValue(n, Map.class);
            list.add(row);
        }
        return list;
    }

    /**
     * 药房库存水位巡检：把药房在架品种的可用量与安全线比一遍，低于线的从药库调拨补齐。
     *
     * <p>链路里的备药只认「这张处方要用的一味药」，没被开到的品种掉到零也不会有人管；
     * 这一条定时跑，补货走真实调拨三步，留痕里能看到每个品种补了多少。
     * 异常一律吞掉并记 warn——巡检挂了不能连累门诊链路。
     */
    public Map<String, Object> sweepPharmacyStock() {
        RolePool current = this.pool;
        if (current == null) {
            // 首次巡检时进程可能还没被看板 init 过，就地登录一次岗位
            init();
            current = this.pool;
        }
        if (current == null) {
            return Map.of("skipped", "岗位池未就绪");
        }
        PharmacyStockSweeper sweeper = this.stockSweeper;
        if (sweeper == null) {
            sweeper = new PharmacyStockSweeper(props, http, current);
            this.stockSweeper = sweeper;
        }
        try {
            PharmacyStockSweeper.Report report = sweeper.sweep();
            recordStockWatch(report);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("scanned", report.scanned());
            m.put("belowLine", report.belowLine());
            m.put("skipped", report.skipped());
            m.put("actions", report.actions());
            return m;
        } catch (Exception e) {
            log.warn("库存水位巡检失败：{}", e.getMessage());
            return Map.of("error", String.valueOf(e.getMessage()));
        }
    }

    /** 巡检结果写留痕：观察台按实例看，补了哪几个品种、补到多少，都落在环节里。 */
    private void recordStockWatch(PharmacyStockSweeper.Report report) {
        if (persist == null || !report.moved()) {
            return;
        }
        try {
            int failed = (int) report.actions().stream().filter(a -> !a.ok()).count();
            Long instanceId = persist.startInstance(new SimPersistService.InstanceCreate(
                    "PHARMACY_STOCK", "药房库存水位巡检", null, null, null, null, null, null,
                    "库存巡检", null, "PHARMACY_STOCK:" + System.currentTimeMillis(), null));
            List<SimPersistService.StepRecord> steps = new ArrayList<>();
            for (PharmacyStockSweeper.Action a : report.actions()) {
                steps.add(new SimPersistService.StepRecord(
                        a.drugName(), "pharmacist", "/pharmacy/drugTransfer", null, null,
                        a.ok(), null,
                        "安全线 " + a.line() + "，可用 " + a.before() + "，申请 " + a.request() + "：" + a.result()));
            }
            persist.appendSteps(instanceId, steps);
            persist.finishInstance(instanceId, failed == 0 ? "SUCCESS" : "ABORTED",
                    "库存巡检", failed == 0 ? null : failed + " 个品种未补上", null,
                    "低于安全线 " + report.belowLine() + " 个，本轮处置 " + report.actions().size() + " 个");
            persist.bumpDaily("PHARMACY_STOCK", "total", 1, null);
            persist.bumpDaily("PHARMACY_STOCK", failed == 0 ? "ok" : "bizError", 1, null);
        } catch (Exception e) {
            log.warn("[simlab-persist] 库存巡检留痕失败: {}", e.getMessage());
        }
    }

    /**
     * 采购需求巡检：按在库水位、近期消耗、批次效期与设备状态决定「要不要买、买多少」。
     *
     * <p>和库存水位巡检的分工：那条管「药房→药库」的院内调拨，这条管「药库→供应商」的进货，
     * 一条单只有在品种真撑不到覆盖天数（或在途量不足、远期批次断档）时才会开出来。
     * 到货入库隔天做，采购单上留下的入库单号是 HIS 自己的凭证。
     */
    public Map<String, Object> sweepProcurement() {
        RolePool current = this.pool;
        if (current == null) {
            init();
            current = this.pool;
        }
        if (current == null) {
            return Map.of("skipped", "岗位池未就绪");
        }
        ProcurementSweeper sweeper = this.procurementSweeper;
        if (sweeper == null) {
            sweeper = new ProcurementSweeper(props, http, current);
            this.procurementSweeper = sweeper;
        }
        try {
            ProcurementSweeper.Report report = sweeper.sweep();
            recordProcurement(report);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("drugScanned", report.drugScanned());
            m.put("consumableScanned", report.consumableScanned());
            m.put("equipmentScanned", report.equipmentScanned());
            m.put("received", report.inTransitReceived());
            m.put("placed", report.placed());
            m.put("failed", report.failed());
            m.put("skipped", report.skipped());
            m.put("actions", report.actions());
            return m;
        } catch (Exception e) {
            log.warn("采购需求巡检失败：{}", e.getMessage());
            return Map.of("error", String.valueOf(e.getMessage()));
        }
    }

    /**
     * 采购巡检结果写留痕：一条动作一个环节，观察台按 PROCUREMENT 实例回看「为什么买」。
     *
     * <p>「扫过但没到采购线」也要落一条实例——这一天的巡检记录本身就是节拍器的判重依据，
     * 只在有动作时才写，会让静默日重启后反复补跑。三个分支一台设备/一个品种都没扫到，
     * 基本是 HIS 不可用，这种情况不落痕，留给下一轮重试。
     */
    private void recordProcurement(ProcurementSweeper.Report report) {
        if (persist == null) {
            return;
        }
        int scanned = report.drugScanned() + report.consumableScanned() + report.equipmentScanned();
        if (scanned <= 0) {
            log.warn("采购巡检三个分支都没扫到数据，疑似 HIS 不可用，本轮不落留痕，下一轮重试");
            return;
        }
        try {
            int failed = (int) report.failed();
            Long instanceId = persist.startInstance(new SimPersistService.InstanceCreate(
                    "PROCUREMENT", "采购需求巡检", null, null, null, null, null, null,
                    "采购巡检", null, "PROCUREMENT:" + System.currentTimeMillis(), null));
            List<SimPersistService.StepRecord> steps = new ArrayList<>();
            for (ProcurementSweeper.Action a : report.actions()) {
                steps.add(new SimPersistService.StepRecord(
                        a.kind() + "·" + a.subject(), procurementRole(a.kind()),
                        procurementPath(a.kind()), null, null, a.ok(), null, a.detail()));
            }
            persist.appendSteps(instanceId, steps);
            persist.finishInstance(instanceId, failed == 0 ? "SUCCESS" : "ABORTED",
                    "采购巡检", failed == 0 ? null : failed + " 条动作未完成", null,
                    "药品 " + report.drugScanned() + " 个品种、耗材 " + report.consumableScanned()
                            + " 个品种、设备 " + report.equipmentScanned() + " 台；下单/建批 "
                            + report.placed() + " 条，到货入库 " + report.inTransitReceived() + " 张"
                            + (report.placed() == 0 && report.inTransitReceived() == 0
                            ? "，未到采购线" : ""));
            persist.bumpDaily("PROCUREMENT", "total", 1, null);
            persist.bumpDaily("PROCUREMENT", "placed", report.placed(), null);
            persist.bumpDaily("PROCUREMENT", failed == 0 ? "ok" : "bizError", 1, null);
        } catch (Exception e) {
            log.warn("[simlab-persist] 采购巡检留痕失败: {}", e.getMessage());
        }
    }

    private static String procurementRole(String kind) {
        return switch (kind) {
            case "DRUG", "RECEIVE" -> "warehouse";
            case "CONSUMABLE" -> "supplies";
            case "EQUIPMENT" -> "asset";
            default -> "warehouse";     // 采购单只可能是药库口径，别把留痕挂到只读的管理员名下
        };
    }

    private static String procurementPath(String kind) {
        return switch (kind) {
            case "DRUG" -> "/purchase/upsert";
            case "RECEIVE" -> "/drugInbound/stockIn";
            case "CONSUMABLE" -> "/supplies/stockUpsert";
            case "EQUIPMENT" -> "/equipment/equipment/listPage";
            default -> "/purchase/upsert";
        };
    }

    /**
     * 设备维保巡检：把到了保养周期的在用设备登记一遍保养，档案里的「下次维保日期」随之往后推。
     *
     * <p>这件事只能由「设备科登记保养」来推动：档案上的下次维保日期是最近维保日期 + 周期现算的，
     * 没人登记就永远逾期。一天最多做几台，跟真实设备科的排期产能对上。
     */
    public Map<String, Object> sweepEquipmentMaintain() {
        RolePool current = this.pool;
        if (current == null) {
            init();
            current = this.pool;
        }
        if (current == null) {
            return Map.of("skipped", "岗位池未就绪");
        }
        com.cs.simlab.biz.journey.EquipmentMaintainSweeper sweeper = this.maintainSweeper;
        if (sweeper == null) {
            sweeper = new com.cs.simlab.biz.journey.EquipmentMaintainSweeper(props, http, current);
            this.maintainSweeper = sweeper;
        }
        try {
            com.cs.simlab.biz.journey.EquipmentMaintainSweeper.Report report = sweeper.sweep();
            recordMaintain(report);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("scanned", report.scanned());
            m.put("due", report.due());
            m.put("assigned", report.assigned());
            m.put("maintained", report.maintained());
            m.put("failed", report.failed());
            m.put("skipped", report.skipped());
            m.put("actions", report.actions());
            return m;
        } catch (Exception e) {
            log.warn("设备维保巡检失败：{}", e.getMessage());
            return Map.of("error", String.valueOf(e.getMessage()));
        }
    }

    /**
     * 维保巡检结果写留痕：一台设备一个环节，观察台按 MAINTAIN 实例回看「哪台该保养、做完没有」。
     * 扫到设备但一台都没到期也要落一条实例——它是节拍器按日判重的依据。
     */
    private void recordMaintain(com.cs.simlab.biz.journey.EquipmentMaintainSweeper.Report report) {
        if (persist == null || report.scanned() <= 0) {
            return;
        }
        try {
            int failed = (int) report.failed();
            Long instanceId = persist.startInstance(new SimPersistService.InstanceCreate(
                    "MAINTAIN", "设备维保巡检", null, null, null, null, null, null,
                    "维保巡检", null, "MAINTAIN:" + System.currentTimeMillis(), null));
            List<SimPersistService.StepRecord> steps = new ArrayList<>();
            for (com.cs.simlab.biz.journey.EquipmentMaintainSweeper.Action a : report.actions()) {
                steps.add(new SimPersistService.StepRecord(
                        a.subject(), "asset", "/equipment/maintain/order/finish", null, null,
                        a.ok(), null, a.detail()));
            }
            persist.appendSteps(instanceId, steps);
            persist.finishInstance(instanceId, failed == 0 ? "SUCCESS" : "ABORTED",
                    "维保巡检", failed == 0 ? null : failed + " 台未处理成功", null,
                    "到期计划 " + report.due() + " 条，新派工 " + report.assigned()
                            + " 单，本轮完工 " + report.maintained() + " 台");
            persist.bumpDaily("MAINTAIN", "total", 1, null);
            persist.bumpDaily("MAINTAIN", "maintained", report.maintained(), null);
            persist.bumpDaily("MAINTAIN", failed == 0 ? "ok" : "bizError", 1, null);
        } catch (Exception e) {
            log.warn("[simlab-persist] 维保巡检留痕失败: {}", e.getMessage());
        }
    }

    /**
     * 超时催办办理：把池内医生名下草稿超时待办捞出来，由医生本人 token 真实调 HIS 结诊/提交。
     *
     * <p>与库存巡检同一节奏：异常吞掉记 warn，巡检挂了不连累门诊链路；办理凭证（病历日志、签名）
     * 都在 HIS 侧，这里只落仿真留痕，不改 HIS 任何代码。
     */
    public Map<String, Object> sweepDraftOverdue() {
        RolePool current = this.pool;
        if (current == null) {
            init();
            current = this.pool;
        }
        if (current == null) {
            return Map.of("skipped", "岗位池未就绪");
        }
        DraftOverdueSweeper sweeper = this.draftSweeper;
        if (sweeper == null) {
            sweeper = new DraftOverdueSweeper(props, http, current);
            this.draftSweeper = sweeper;
        }
        try {
            DraftOverdueSweeper.Report report = sweeper.sweep();
            recordDraftWatch(report);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("scanned", report.scanned());
            m.put("handled", report.handled());
            m.put("failed", report.failed());
            m.put("skippedCount", report.skippedCount());
            m.put("skipped", report.skipped());
            m.put("actions", report.actions());
            lastDraftWatch = m;
            return m;
        } catch (Exception e) {
            log.warn("超时催办办理失败：{}", e.getMessage());
            return Map.of("error", String.valueOf(e.getMessage()));
        }
    }

    /**
     * 员工签到仿真：读当天已发布上班班次，按班次起止时刻用员工本人账号调 HIS 自助打卡
     * （{@code /system/staffAttendance/myCheckIn|myCheckOut}）——打卡是「人来上班」的物理动作，
     * 演示环境没有考勤机，由仿真代替员工在顶栏点那一下；顶栏胶囊与「今日在岗」的到岗时间都由此而来。
     */
    public Map<String, Object> sweepStaffAttendance() {
        com.cs.simlab.biz.journey.StaffAttendanceSim sim = this.attendanceSim;
        if (sim == null) {
            sim = new com.cs.simlab.biz.journey.StaffAttendanceSim(props, http, auth);
            this.attendanceSim = sim;
        }
        try {
            com.cs.simlab.biz.journey.StaffAttendanceSim.Report report = sim.tick();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("scanned", report.scanned());
            m.put("due", report.due());
            m.put("checkedIn", report.checkedIn());
            m.put("checkedOut", report.checkedOut());
            m.put("backfilled", report.backfilled());
            m.put("skippedNoAccount", report.skippedNoAccount());
            m.put("failed", report.failed());
            if (report.note() != null) {
                m.put("note", report.note());
            }
            attendanceStats = m;
            return m;
        } catch (Exception e) {
            log.warn("员工签到仿真失败：{}", e.getMessage());
            return Map.of("error", String.valueOf(e.getMessage()));
        }
    }

    /**
     * 门诊就诊超时接管：把叫号后长时间停在「就诊中」、活跃接诊循环已不在的残留单，
     * 用经治医生本人 token 补科室对口病历强结诊（不开处方、不产生药费），放通队列。
     * 与 {@link #sweepDraftOverdue()} 的区别：后者处理已有病历草稿的催办，这里处理没建病历的中断单。
     */
    public Map<String, Object> sweepStaleConsult() {
        RolePool current = this.pool;
        if (current == null) {
            init();
            current = this.pool;
        }
        if (current == null) {
            return Map.of("skipped", "岗位池未就绪");
        }
        StaleConsultSweeper sweeper = this.staleConsultSweeper;
        if (sweeper == null) {
            sweeper = new StaleConsultSweeper(props, http, current);
            this.staleConsultSweeper = sweeper;
        }
        try {
            StaleConsultSweeper.Report report = sweeper.sweep();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("scanned", report.scanned());
            m.put("handled", report.handled());
            m.put("failed", report.failed());
            m.put("skippedCount", report.skippedCount());
            if (report.skipped() != null) {
                m.put("skipped", report.skipped());
            }
            return m;
        } catch (Exception e) {
            log.warn("就诊超时接管失败：{}", e.getMessage());
            return Map.of("error", String.valueOf(e.getMessage()));
        }
    }

    /** 催办办理结果写留痕：一份待办一条环节，观察台按 DRAFT_OVERDUE 实例回看。 */
    private void recordDraftWatch(DraftOverdueSweeper.Report report) {
        if (persist == null || !report.moved()) {
            return;
        }
        try {
            int failed = report.failed();
            Long instanceId = persist.startInstance(new SimPersistService.InstanceCreate(
                    "DRAFT_OVERDUE", "超时催办办理", null, null, null, null, null, null,
                    "催办办理", null, "DRAFT_OVERDUE:" + System.currentTimeMillis(), null));
            List<SimPersistService.StepRecord> steps = new ArrayList<>();
            for (DraftOverdueSweeper.Action a : report.actions()) {
                steps.add(new SimPersistService.StepRecord(
                        a.kind() + " · " + (a.patientName().isBlank() ? a.title() : a.patientName()),
                        a.doctorName(), a.path(), a.httpStatus(), a.bizCode(),
                        a.ok(), a.ms(), a.result()));
            }
            persist.appendSteps(instanceId, steps);
            persist.finishInstance(instanceId, failed == 0 ? "SUCCESS" : "ABORTED",
                    "催办办理", failed == 0 ? null : failed + " 份未办成", null,
                    "待办 " + report.scanned() + " 份，本轮办理 " + report.handled()
                            + " 份，跳过 " + report.skippedCount() + " 份");
            persist.bumpDaily("DRAFT_OVERDUE", "total", 1, null);
            persist.bumpDaily("DRAFT_OVERDUE", failed == 0 ? "ok" : "bizError", 1, null);
        } catch (Exception e) {
            log.warn("[simlab-persist] 催办办理留痕失败: {}", e.getMessage());
        }
    }

    /** 危急值闭环办理：用池内临床持权账号把 HIS 里待接收/已接收未处置的危急值接收并处置闭环。 */
    public Map<String, Object> sweepCriticalValues() {
        RolePool current = this.pool;
        if (current == null) {
            init();
            current = this.pool;
        }
        if (current == null) {
            return Map.of("skipped", "岗位池未就绪");
        }
        com.cs.simlab.biz.journey.CriticalValueSweeper sweeper = this.criticalValueSweeper;
        if (sweeper == null) {
            sweeper = new com.cs.simlab.biz.journey.CriticalValueSweeper(props, http, current);
            this.criticalValueSweeper = sweeper;
        }
        try {
            com.cs.simlab.biz.journey.CriticalValueSweeper.Report report = sweeper.sweep();
            recordCriticalValueWatch(report);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("scanned", report.scanned());
            m.put("handled", report.handled());
            m.put("failed", report.failed());
            m.put("skippedCount", report.skippedCount());
            m.put("skipped", report.skipped());
            m.put("actions", report.actions());
            lastCriticalValueWatch = m;
            return m;
        } catch (Exception e) {
            log.warn("危急值闭环办理失败：{}", e.getMessage());
            return Map.of("error", String.valueOf(e.getMessage()));
        }
    }

    /** 危急值办理结果写留痕：观察台按 CRITICAL_VALUE 实例回看。 */
    private void recordCriticalValueWatch(com.cs.simlab.biz.journey.CriticalValueSweeper.Report report) {
        if (persist == null || !report.moved()) {
            return;
        }
        try {
            int failed = report.failed();
            Long instanceId = persist.startInstance(new SimPersistService.InstanceCreate(
                    "CRITICAL_VALUE", "危急值接收处置", null, null, null, null, null, null,
                    "危急值办理", null, "CRITICAL_VALUE:" + System.currentTimeMillis(), null));
            List<SimPersistService.StepRecord> steps = new ArrayList<>();
            for (com.cs.simlab.biz.journey.CriticalValueSweeper.Action a : report.actions()) {
                String title = "危急值 " + a.criticalNo() + " · " + a.patientName() + " · " + a.itemName();
                steps.add(new SimPersistService.StepRecord(
                        title, a.handlerName(), a.path(), a.httpStatus(), a.bizCode(),
                        a.ok(), a.ms(), a.result()));
            }
            persist.appendSteps(instanceId, steps);
            persist.finishInstance(instanceId, failed == 0 ? "SUCCESS" : "ABORTED",
                    "危急值办理", failed == 0 ? null : failed + " 条未办成", null,
                    "待处理 " + report.scanned() + " 条，本轮办理 " + report.handled()
                            + " 条，失败 " + report.failed() + " 条");
            persist.bumpDaily("CRITICAL_VALUE", "total", 1, null);
            persist.bumpDaily("CRITICAL_VALUE", failed == 0 ? "ok" : "bizError", 1, null);
        } catch (Exception e) {
            log.warn("[simlab-persist] 危急值办理留痕失败: {}", e.getMessage());
        }
    }

    /** 设备告警处理：用池内设备科岗位账号把 HIS 设备告警中心里待处理的告警走 handle 接口人工闭环。 */
    public Map<String, Object> sweepDeviceAlarms() {
        RolePool current = this.pool;
        if (current == null) {
            init();
            current = this.pool;
        }
        if (current == null) {
            return Map.of("skipped", "岗位池未就绪");
        }
        com.cs.simlab.biz.journey.DeviceAlarmSweeper sweeper = this.deviceAlarmSweeper;
        if (sweeper == null) {
            sweeper = new com.cs.simlab.biz.journey.DeviceAlarmSweeper(props, http, current);
            this.deviceAlarmSweeper = sweeper;
        }
        try {
            com.cs.simlab.biz.journey.DeviceAlarmSweeper.Report report = sweeper.sweep();
            recordDeviceAlarmWatch(report);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("scanned", report.scanned());
            m.put("handled", report.handled());
            m.put("failed", report.failed());
            m.put("skippedCount", report.skippedCount());
            m.put("skipped", report.skipped());
            m.put("actions", report.actions());
            lastDeviceAlarmWatch = m;
            return m;
        } catch (Exception e) {
            log.warn("设备告警处理失败：{}", e.getMessage());
            return Map.of("error", String.valueOf(e.getMessage()));
        }
    }

    /** 设备告警处理结果写留痕：观察台按 DEVICE_ALARM 实例回看。 */
    private void recordDeviceAlarmWatch(com.cs.simlab.biz.journey.DeviceAlarmSweeper.Report report) {
        if (persist == null || !report.moved()) {
            return;
        }
        try {
            int failed = report.failed();
            Long instanceId = persist.startInstance(new SimPersistService.InstanceCreate(
                    "DEVICE_ALARM", "设备告警处理", null, null, null, null, null, null,
                    "设备告警办理", null, "DEVICE_ALARM:" + System.currentTimeMillis(), null));
            List<SimPersistService.StepRecord> steps = new ArrayList<>();
            for (com.cs.simlab.biz.journey.DeviceAlarmSweeper.Action a : report.actions()) {
                String title = "设备告警 " + (a.deviceNo().isBlank() ? a.deviceType() : a.deviceNo())
                        + " · " + a.eventCodeText() + " · " + a.levelText();
                steps.add(new SimPersistService.StepRecord(
                        title, a.handlerName(), a.path(), a.httpStatus(), a.bizCode(),
                        a.ok(), a.ms(), a.result()));
            }
            persist.appendSteps(instanceId, steps);
            persist.finishInstance(instanceId, failed == 0 ? "SUCCESS" : "ABORTED",
                    "设备告警办理", failed == 0 ? null : failed + " 条未办成", null,
                    "待处理 " + report.scanned() + " 条，本轮处理 " + report.handled()
                            + " 条，失败 " + report.failed() + " 条");
            persist.bumpDaily("DEVICE_ALARM", "total", 1, null);
            persist.bumpDaily("DEVICE_ALARM", failed == 0 ? "ok" : "bizError", 1, null);
        } catch (Exception e) {
            log.warn("[simlab-persist] 设备告警处理留痕失败: {}", e.getMessage());
        }
    }

    /** 设备实时快照（按类型过滤），看板与联调用。 */
    public List<Map<String, Object>> deviceSnapshot(String type) {
        List<Map<String, Object>> all = devices.snapshot();
        if (type == null || type.isBlank()) {
            return all;
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> d : all) {
            if (type.equals(d.get("deviceType"))) {
                out.add(d);
            }
        }
        return out;
    }

    /** 拔掉/接回市电：插电款设备演示"转运、插座松脱、停电"时用。 */
    public Map<String, Object> setMains(String deviceId, boolean on) {
        Map<String, Object> out = new LinkedHashMap<>();
        boolean ok = on
                ? devices.plugIn(deviceId, "护士接回市电，电池回充")
                : devices.unplug(deviceId, "护士拔掉市电（转运/插座松脱），转后备电池");
        out.put("ok", ok);
        out.put("device", deviceId);
        out.put("mains", on);
        out.put("battery", batteryOf(deviceId));
        return out;
    }

    /** 手工把某台泵"上电上岗"（设备科发放后备用泵第一次出数），不改 HIS 绑定。 */
    public Map<String, Object> adoptDevice(String deviceId, String bed, double rate, double remaining) {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            var pump = devices.adoptInfusion(deviceId, bed == null ? "" : bed, rate, remaining);
            out.put("ok", pump != null);
            out.put("device", deviceId);
            out.put("state", pump == null ? "" : pump.snapshot().get("state"));
        } catch (Exception e) {
            out.put("ok", false);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /** 电池款设备清单（电量 + 是否靠换电恢复），换电调度台/看板用。 */
    public List<Map<String, Object>> batteryDevices() {
        return devices.batteryDevices();
    }

    /** 演示用：把电池款设备的电量压到指定值，下一次上报就会触发换电提醒。 */
    public Map<String, Object> forceBattery(String deviceId, double pct) {        Map<String, Object> out = new LinkedHashMap<>();
        boolean ok = devices.forceBatteryPct(deviceId, pct);
        out.put("ok", ok);
        out.put("device", deviceId);
        out.put("battery", batteryOf(deviceId));
        out.put("message", ok ? "" : "该设备没有电池或编号不存在");
        return out;
    }

    /**
     * 演示用：把一台在输的泵余量压到指定值。
     * 换瓶闭环要走「余量不足 → 输空 → 护士换瓶 → 泵恢复」整段，正常速率下要等几个小时，
     * 这个口只改余量、不伪造换瓶动作，后面仍然是真实的滴速下降与告警上报。
     */
    public Map<String, Object> forceInfusionRemaining(String deviceId, double ml) {
        Map<String, Object> out = new LinkedHashMap<>();
        boolean ok = devices.forceInfusionRemaining(deviceId, ml);
        out.put("ok", ok);
        out.put("device", deviceId);
        out.put("remainingMl", ml);
        out.put("message", ok ? "" : "编号不存在，或该设备不是输液泵");
        return out;
    }

    /**
     * 现场换电：护士/设备科到床边换电池（或换腕带），设备侧电量复位、继续工作，
     * <b>绑定关系不动</b>——换电不是换机，HIS 里不会产生解绑/申领单据。
     */
    public Map<String, Object> replaceBattery(String deviceId, String operator) {
        Map<String, Object> out = new LinkedHashMap<>();
        boolean ok = devices.replaceBattery(deviceId, operator == null ? "设备科" : operator);
        out.put("ok", ok);
        out.put("device", deviceId);
        out.put("battery", batteryOf(deviceId));
        out.put("message", ok ? "换电完成，设备继续在用" : "该设备不是电池款（插电款换电没有意义）");
        return out;
    }

    public RolePool pool() {
        return pool;
    }

    /**
     * 护理排班仿真：按科室护士长账号铺班、片区科护士长审核、护理部主任备案。
     *
     * <p>懒建：只在第一次触发时登录那批排班账号。门诊链路正常跑的时候，
     * 这 50 多个账号一个都不登录，免得启动就多五十次 SM2 握手。
     */
    public NurseRosterService nurseRoster() {
        NurseRosterService s = this.nurseRoster;
        if (s == null) {
            synchronized (this) {
                if (nurseRoster == null) {
                    nurseRoster = new NurseRosterService(props, new JsonHttp(props.getBaseUrl()));
                }
                s = nurseRoster;
            }
        }
        return s;
    }

    /**
     * 全院总值班：四条线各认各的归口，缺权限/缺资质/缺点位都落成缺口，不拿管理员兜底。
     *
     * <p>懒建：平时门诊链路正常跑的时候一条总值班请求都不发。
     */
    public DutyRosterService dutyRoster() {
        DutyRosterService s = this.dutyRoster;
        if (s == null) {
            synchronized (this) {
                if (dutyRoster == null) {
                    JsonHttp http = new JsonHttp(props.getBaseUrl());
                    dutyRoster = new DutyRosterService(props, http, new AuthClient(http));
                    // 总值班的候选人是全院各科的医生，归口排班员只读得到自己科：
                    // 拿医务调配员（全院数据范围）去读「这个人今天有没有空」，读不动再用归口账号
                    dutyRoster.setWideReader(pool.one("hr"));
                    dutyRoster.setRuleReader(pool.one("admin"));
                }
                s = dutyRoster;
            }
        }
        return s;
    }

    /** 科室医生值班在岗排班：懒建，平时门诊链路一条医生在岗请求都不发。 */
    public DutyDoctorRosterService dutyDoctorRoster() {
        DutyDoctorRosterService s = this.dutyDoctorRoster;
        if (s == null) {
            synchronized (this) {
                if (dutyDoctorRoster == null) {
                    if (this.pool == null) {
                        this.init(false);
                    }
                    JsonHttp http = new JsonHttp(props.getBaseUrl());
                    dutyDoctorRoster = new DutyDoctorRosterService(props, http, props.getDutyDoctor());
                    dutyDoctorRoster.setRuleReader(pool.one("admin"));
                }
                s = dutyDoctorRoster;
            }
        }
        return s;
    }

    /** 行政/前台岗在岗仿真；懒建，岗位类别与角色码走 duty-admin 配置。 */
    public DutyDoctorRosterService dutyAdminRoster() {
        DutyDoctorRosterService s = this.dutyAdminRoster;
        if (s == null) {
            synchronized (this) {
                if (dutyAdminRoster == null) {
                    if (this.pool == null) {
                        this.init(false);
                    }
                    JsonHttp http = new JsonHttp(props.getBaseUrl());
                    dutyAdminRoster = new DutyDoctorRosterService(props, http, props.getDutyAdmin());
                    dutyAdminRoster.setRuleReader(pool.one("admin"));
                }
                s = dutyAdminRoster;
            }
        }
        return s;
    }

    /** 护理花名册补齐：懒建，平时门诊链路一条补人请求都不发。 */
    public NurseRosterTopUpService nurseRosterTopUp() {
        NurseRosterTopUpService s = this.nurseRosterTopUp;
        if (s == null) {
            synchronized (this) {
                if (nurseRosterTopUp == null) {
                    nurseRosterTopUp = new NurseRosterTopUpService(props, new JsonHttp(props.getBaseUrl()));
                }
                s = nurseRosterTopUp;
            }
        }
        return s;
    }

    /** 号源/药品/项目主数据缓存：门诊输液要按科室取号、按关键字解析治疗项目，共用一份。 */
    public MasterDataService masterData() {
        return master;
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

    public Map<String, Object> status() {        Map<String, Object> m = new LinkedHashMap<>();
        m.put("running", running);
        m.put("mode", mode);
        m.put("uptimeSec", running && startedAt != null
                ? java.time.Duration.between(startedAt, Instant.now()).getSeconds() : 0);
        m.put("roles", pool == null ? Map.of() : pool.snapshot());
        m.put("slots", master == null ? 0 : master.slotCount());
        // 当班看板：今天开了多少出诊单元、目标多少号、已经挂了多少（观察台据此判断"用没用满"）
        m.put("opdBoard", master == null ? Map.of() : master.boardStats());
        // 门诊预约簿：未来几天已经约住多少号（HIS 的预约看板要靠它才有数）
        m.put("appointBook", appointBookStats);
        // 重复预约号收口：最近一轮退掉多少多余号
        m.put("appointCleanup", appointCleanupStats);
        // 预约到院台：当天约好的号里抽了多少人今天真来（没来的留给日终结转）
        m.put("arrivals", arrivalDesk == null ? Map.of() : arrivalDesk.snapshot());
        m.put("arrivalsLeft", arrivalDesk == null ? 0 : arrivalDesk.remaining());
        // 队头那一位的号源时段：到院按时段放人，看板据此说明「对的号还没到点」
        m.put("arrivalsNextSlot", arrivalDesk == null ? "" : arrivalDesk.nextDueSlot());
        // 日终结转：昨天及以前的遗留收口了没有
        m.put("dayEndSettle", dayEndSettleStats);
        // 开诊就绪：哪个科今天真能挂号→签到→接诊，哪个科因为没分诊护士不放号
        m.put("readiness", readinessStats);
        m.put("opdNurseRoster", opdNurseStats);
        Map<String, Object> pace = new LinkedHashMap<>();
        pace.put("minSeconds", props.getJourney().getPaceMinSeconds());
        pace.put("maxSeconds", props.getJourney().getPaceMaxSeconds());
        pace.put("business", props.getJourney().getBusinessStart() + "-" + props.getJourney().getBusinessEnd());
        m.put("pace", pace);
        m.put("funnel", funnel());
        m.put("metrics", metrics.snapshot());
        m.put("recentFailures", List.copyOf(recentFailures));
        m.put("draftWatch", lastDraftWatch);
        m.put("criticalValueWatch", lastCriticalValueWatch);
        m.put("deviceAlarmWatch", lastDeviceAlarmWatch);
        m.put("staffAttendance", attendanceStats);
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
