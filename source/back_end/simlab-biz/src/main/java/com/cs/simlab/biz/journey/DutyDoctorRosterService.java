package com.cs.simlab.biz.journey;

import com.cs.simlab.biz.auth.AuthClient;
import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 科室在岗排班补铺：按定额给临床/医技科室补某一岗位类别的在岗班，消除排班总览的人力缺口对照。
 *
 * <p>缺口对照读核心出勤表 {@code biz_staff_schedule}（按岗位类别、duty_status=1、
 * publish_status ∈ {2,4}），与门诊号源池是两张表、两条链路。这里只补「当天在岗」这一事实，
 * 不挂门诊号源、不占诊室；门诊出诊号源仍由 {@code ScheduleSeeder} 铺。
 *
 * <p>岗位归属：写班走科室排班员(10038，data_scope=3 本科室)，审核走系统管理员(10012，岗位排班审核全局豁免)。
 * 人员池从科室员工清单动态拉取（角色码见品种配置），不在配置里硬编码工号。
 *
 * <p>幂等：当天同科室同人已有在岗行（草稿/待审核/已发布）就不重复写；整周提交、审核发布按科室批量流转。
 */
public final class DutyDoctorRosterService {

    private static final Logger log = LoggerFactory.getLogger(DutyDoctorRosterService.class);

    /** 排班域（StaffScheduleScopeEnum）：2-急诊值班，1-岗位出勤，3-门诊/住院岗位出勤。 */
    private static final int SCOPE_ER = 2;
    private static final int SCOPE_STAFF = 1;
    private static final int SCOPE_OPD = 3;

    /** 出勤状态：1-上班。 */
    private static final int DUTY_WORK = 1;
    /** 响应形态：1-坐班。 */
    private static final int ATTEND_ON_SITE = 1;

    /** 窗口白班：医技/收费窗口岗班次，品种配置决定是否排除。 */
    private static final long WINDOW_SHIFT = 896730000000000106L;
    /** 急诊科室：值班域 ER，急诊白班。 */
    private static final Set<Long> ER_DEPTS = Set.of(19580048L, 19580049L, 19580051L);

    private final BizSimProperties props;
    private final JsonHttp http;
    private final BizSimProperties.DutyDoctor cfg;
    private final AuthClient auth;
    private final ObjectMapper mapper = new ObjectMapper();
    /**
     * 排班闸门：本科室人员身上往往已经压着总值班/急诊夜班（
     * {@code DutyRosterService} 先写的那一条），补班前先看这一天这个人还能不能上，
     * 不能就换人 —— 而不是写进去让 HIS 按「岗后最短休息」拒掉。
     */
    private final RosterGate gate;

    /** HIS 库直读人员目录：科室医师池是「读」，一条 SQL 取全，不再按科室分页问接口。 */
    private final HisDbDirectory hisDb;

    /** 账号 → 已切好岗位的会话。 */
    private final Map<String, RoleSession> sessions = new HashMap<>();

    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile String phase = "idle";
    private volatile int deptsDone;
    private volatile int deptsTotal;
    private volatile Map<String, Object> lastRun = new LinkedHashMap<>();

    public DutyDoctorRosterService(BizSimProperties props, JsonHttp http, BizSimProperties.DutyDoctor cfg) {
        this.props = props;
        this.http = http;
        this.cfg = cfg;
        this.auth = new AuthClient(http);
        this.hisDb = HisDbDirectory.from(props);
        this.gate = new RosterGate(http);
        this.gate.setArbiter(RosterArbiter.of(props));
    }

    // ───────────────────────── 对外入口 ─────────────────────────

    /** 读单元规则表用的账号（科室排班员没有 planRule:list）。 */
    public void setRuleReader(RoleSession session) {
        this.gate.setRuleReader(session);
    }

    /** 后台跑：HTTP 触发不能等整周，起一条虚拟线程，进度走 status()。 */
    public Map<String, Object> runAsync() {
        if (!cfg.isEnabled()) {
            return Map.of("code", 400, "message", cfg.getKindName() + "在岗仿真未开启");
        }
        if (!running.compareAndSet(false, true)) {
            Map<String, Object> busy = new LinkedHashMap<>();
            busy.put("code", 409);
            busy.put("message", "上一轮补班还没跑完（" + phase + " " + deptsDone + "/" + deptsTotal + "）");
            return busy;
        }
        Thread.ofVirtual().name("duty-" + cfg.getKindName()).start(() -> {
            try {
                run();
            } catch (Exception e) {
                log.warn("{}在岗排班中断：{}", cfg.getKindName(), e.getMessage(), e);
                lastRun = result(500, e.getMessage());
            } finally {
                running.set(false);
                phase = "idle";
            }
        });
        Map<String, Object> started = new LinkedHashMap<>();
        started.put("code", 200);
        started.put("message", "已开始补" + cfg.getKindName() + "在岗班");
        return started;
    }

    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("running", running.get());
        out.put("phase", phase);
        out.put("deptsDone", deptsDone);
        out.put("deptsTotal", deptsTotal);
        out.put("lastRun", lastRun);
        return out;
    }

    /** 同步跑：本周起连续 weeks 周，逐科补在岗班并整周提交、审核发布。 */
    public Map<String, Object> run() {
        long t0 = System.currentTimeMillis();
        int weeks = Math.max(1, cfg.getWeeks());
        List<BizSimProperties.DutyDoctor.Dept> depts = resolveDepts();
        List<Map<String, Object>> results = new ArrayList<>();
        deptsTotal = depts.size();
        deptsDone = 0;
        phase = "load";
        log.info("{}在岗排班开始：{} 个科室 × {} 周", cfg.getKindName(), depts.size(), weeks);

        for (BizSimProperties.DutyDoctor.Dept dept : depts) {
            phase = "dept " + dept.getDeptId();
            try {
                results.add(runDept(dept, weeks));
            } catch (Exception e) {
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("deptId", String.valueOf(dept.getDeptId()));
                err.put("deptName", dept.getDeptName());
                err.put("status", "error");
                err.put("message", e.getMessage());
                results.add(err);
                log.warn("科室 {} 补班失败：{}", dept.getDeptId(), e.getMessage());
            }
            deptsDone++;
        }

        Map<String, Object> summary = result(200, null);
        summary.put("depts", depts.size());
        summary.put("weeks", weeks);
        summary.put("elapsedMs", System.currentTimeMillis() - t0);
        summary.put("details", results);
        lastRun = summary;
        log.info("{}在岗排班完成：{} 个科室，耗时 {} ms", cfg.getKindName(), depts.size(), System.currentTimeMillis() - t0);
        return summary;
    }

    /**
     * 待补科室：配置非空时沿用；配置为空时按定额规则表按品种岗位类别全量拉取。
     *
     * <p>规则 shiftId=0 表示全部班次共用，落默认班次；品种配置决定是否排除窗口白班(106)。
     * 急诊科室走 ER 值班域，其余走品种默认域。
     */
    private List<BizSimProperties.DutyDoctor.Dept> resolveDepts() {
        List<BizSimProperties.DutyDoctor.Dept> deptsCfg = cfg.getDepts();
        if (deptsCfg != null && !deptsCfg.isEmpty()) {
            return deptsCfg;
        }
        ObjectNode body = mapper.createObjectNode();
        body.put("staffType", cfg.getStaffType());
        body.put("orgType", 1);
        body.put("status", 1);
        body.put("pageNum", 1);
        body.put("pageSize", 200);
        CallResult r = http.post("/system/staffPlanRule/listPage", readerSession().token(), body.toString());
        List<BizSimProperties.DutyDoctor.Dept> out = new ArrayList<>();
        if (r.bizCode() != 200) {
            log.warn("拉取{}排班定额规则失败：{}", cfg.getKindName(), r.message());
            return out;
        }
        for (JsonNode rule : r.data().path("records")) {
            long orgId = rule.path("orgId").asLong(0);
            if (orgId <= 0) {
                continue;
            }
            long shiftId = rule.path("shiftId").asLong(0);
            if (cfg.isExcludeWindowShift() && shiftId == WINDOW_SHIFT) {
                continue;
            }
            BizSimProperties.DutyDoctor.Dept d = new BizSimProperties.DutyDoctor.Dept();
            d.setDeptId(orgId);
            d.setDeptName(rule.path("orgName").asText(""));
            d.setScope(ER_DEPTS.contains(orgId) ? "ER" : cfg.getScope());
            d.setShiftId(shiftId == 0 ? cfg.getDefaultShiftId() : shiftId);
            d.setMinStaff(rule.path("minStaff").asInt(1));
            out.add(d);
        }
        log.info("按定额规则拉到{}在岗科室 {} 个", cfg.getKindName(), out.size());
        return out;
    }

    // ───────────────────────── 单科室 ─────────────────────────

    private Map<String, Object> runDept(BizSimProperties.DutyDoctor.Dept dept, int weeks) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("deptId", String.valueOf(dept.getDeptId()));
        out.put("deptName", dept.getDeptName());
        int scope = scopeOf(dept.getScope());

        List<Doctor> pool = loadDoctors(dept.getDeptId());
        out.put("doctorPool", pool.size());
        if (pool.isEmpty()) {
            out.put("status", "skipped");
            out.put("message", "本科室没有可排的" + cfg.getKindName() + "（" + String.join("/", cfg.getRoleCodes()) + " 在职岗位）");
            return out;
        }

        int written = 0;
        int skipped = 0;
        int blocked = 0;
        List<String> blockedWhy = new ArrayList<>();
        String firstError = null;
        List<Map<String, Object>> weekResults = new ArrayList<>();
        LocalDate firstWeek = LocalDate.now().with(TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY));
        List<RoleSession> readers = List.of(readerSession(), writerSession());
        gate.setShiftReaders(readers);
        gate.warmUp();

        for (int w = 0; w < weeks; w++) {
            LocalDate weekStart = firstWeek.plusWeeks(w);
            Map<String, Object> week = new LinkedHashMap<>();
            week.put("weekStart", weekStart.toString());
            weekResults.add(week);
            int weekWritten = 0;
            for (int d = 0; d < 7; d++) {
                LocalDate date = weekStart.plusDays(d);
                Set<Long> onDuty = existingOnDuty(dept.getDeptId(), date);
                // 这一天已经被总值班/夜班占走的人不进候选：写进去只会被 HIS 按岗后休息整条拒掉
                RosterGate.Day busy = gate.day(readers, dept.getDeptId(), date);
                List<Doctor> free = new ArrayList<>(pool.size());
                for (Doctor doc : pool) {
                    String why = busy == null ? null : busy.blockedBy(doc.id(), dept.getShiftId());
                    if (why == null) {
                        free.add(doc);
                        continue;
                    }
                    blocked++;
                    if (blockedWhy.size() < 3) {
                        blockedWhy.add(doc.name() + " " + date + "：" + why);
                    }
                }
                List<Doctor> picked = pick(free, dept.getMinStaff(), date, onDuty);
                for (Doctor doc : picked) {
                    if (onDuty.contains(doc.id())) {
                        skipped++;
                        continue;
                    }
                    CallResult r = upsert(dept, scope, doc, date);
                    if (r.bizCode() == 200) {
                        weekWritten++;
                        onDuty.add(doc.id());
                        if (busy != null) {
                            busy.markBusy(doc.id(), dept.getShiftId());
                        }
                        continue;
                    }
                    RosterGate.Verdict verdict = gate.verdict(r.bizCode(), r.message(),
                            "科室在岗补班 " + date + " 科室 " + dept.getDeptName() + " " + cfg.getKindName() + " " + doc.name());
                    if (verdict.giveUpPerson()) {
                        blocked++;
                        if (blockedWhy.size() < 3) {
                            blockedWhy.add(doc.name() + " " + date + "：" + r.message());
                        }
                        continue;
                    }
                    firstError = firstError == null ? date + " " + r.message() : firstError;
                    log.warn("补班被拒 {} {}：{} {}（{}）", dept.getDeptName(), doc.name(),
                            r.bizCode(), r.message(), verdict.advice());
                }
            }
            written += weekWritten;
            week.put("written", weekWritten);
            // 整周提交（草稿 → 待审核），写班人会话。
            Map<String, Object> submit = weekAction("/system/staffSchedule/submitWeek", dept, weekStart, scope, writerSession());
            week.put("submit", submit.get("message"));
            // 整周审核发布（待审核 → 已发布），管理员会话豁免审核人校验。
            Map<String, Object> audit = weekAction("/system/staffSchedule/auditWeek", dept, weekStart, scope, auditorSession());
            week.put("audit", audit.get("message"));
        }

        out.put("written", written);
        out.put("skipped", skipped);
        out.put("blocked", blocked);
        if (!blockedWhy.isEmpty()) {
            out.put("blockedSample", blockedWhy);
        }
        if (blocked > 0) {
            log.info("科室 {} 补班：写 {} 条，{} 人次因总值班/夜班占用让位（{}）",
                    dept.getDeptName(), written, blocked, String.join("；", blockedWhy));
        }
        if (firstError != null) {
            out.put("batchError", firstError);
        }
        out.put("weeks", weekResults);
        return out;
    }

    /** 拉本科室在职在岗人员：按品种角色码匹配，账号启用且在职，岗位覆盖本次排班日期。 */
    private List<Doctor> loadDoctors(long deptId) {
        // 读走库：一条 SQL 直接按角色码集合 + 科室取人，岗位有效期/在职口径已写在 SQL 里。
        // 接口那条要按科室分页拉 200 行再本地剥岗位，科室人多就漏。
        if (hisDb != null && hisDb.available()) {
            List<HisDbDirectory.Person> rows = hisDb.peopleOfRoles(cfg.getRoleCodes(), deptId);
            if (!rows.isEmpty()) {
                List<Doctor> out = new ArrayList<>();
                Set<Long> seen = new LinkedHashSet<>();
                for (HisDbDirectory.Person p : rows) {
                    if (p.empId() <= 0 || !seen.add(p.empId())) {
                        continue;
                    }
                    out.add(new Doctor(p.empId(), p.empName()));
                }
                return out;
            }
        }
        CallResult r = http.get("/system/employee/listPage?deptId=" + deptId
                        + "&pageNum=1&pageSize=200&status=1&employmentStatus=1",
                readerSession().token());
        if (r.bizCode() != 200) {
            throw new IllegalStateException("取科室员工清单失败：" + r.message());
        }
        List<Doctor> out = new ArrayList<>();
        Set<Long> seen = new LinkedHashSet<>();
        for (JsonNode emp : r.data().path("records")) {
            long empId = emp.path("id").asLong(0);
            if (empId <= 0 || seen.contains(empId)) {
                continue;
            }
            // 兜底：后端若忽略查询参数，本地再拦停用/离职（status=1 启用，employmentStatus=1 在职）。
            if (emp.path("status").asInt(1) != 1 || emp.path("employmentStatus").asInt(1) != 1) {
                continue;
            }
            LocalDate today = LocalDate.now();
            boolean doctorPost = false;
            for (JsonNode post : emp.path("posts")) {
                String roleCode = post.path("roleCode").asText("");
                if (!cfg.getRoleCodes().contains(roleCode)) {
                    continue;
                }
                long postDept = post.path("deptId").asLong(0);
                if (postDept != deptId) {
                    continue;
                }
                if (!postCover(post, today)) {
                    continue;
                }
                doctorPost = true;
                break;
            }
            if (doctorPost && seen.add(empId)) {
                out.add(new Doctor(empId, emp.path("empName").asText("")));
            }
        }
        return out;
    }

    /** 岗位在给定日期有效：生效日 ≤ 日期 ≤ 到期日（空到期视为长期有效）。 */
    private boolean postCover(JsonNode post, LocalDate date) {
        String eff = post.path("effectiveDate").asText("");
        String exp = post.path("expireDate").asText("");
        if (!eff.isBlank() && LocalDate.parse(eff).isAfter(date)) {
            return false;
        }
        return exp.isBlank() || !LocalDate.parse(exp).isBefore(date);
    }

    /** 当天本科室已在岗（上班）的人员集合，用于幂等去重。 */
    private Set<Long> existingOnDuty(long deptId, LocalDate date) {
        ObjectNode body = mapper.createObjectNode();
        body.put("orgType", 1);
        body.put("orgId", deptId);
        body.put("deptId", deptId);
        body.put("startDate", date.toString());
        body.put("endDate", date.toString());
        body.put("staffType", cfg.getStaffType());
        body.put("dutyStatus", DUTY_WORK);
        CallResult r = http.post("/system/staffSchedule/listPage", readerSession().token(), body.toString());
        Set<Long> out = new LinkedHashSet<>();
        if (r.bizCode() != 200) {
            return out;
        }
        for (JsonNode row : r.data().path("records")) {
            out.add(row.path("employeeId").asLong(0));
        }
        return out;
    }

    /** 按定额轮转选员：池内够取定额，不够全排；同一天不重复选已在岗的人。 */
    private List<Doctor> pick(List<Doctor> pool, int minStaff, LocalDate date, Set<Long> onDuty) {
        List<Doctor> free = new ArrayList<>();
        for (Doctor doc : pool) {
            if (!onDuty.contains(doc.id())) {
                free.add(doc);
            }
        }
        if (free.isEmpty()) {
            return List.of();
        }
        int need = Math.min(Math.max(1, minStaff), free.size());
        int offset = Math.floorMod((int) (date.toEpochDay() % free.size()), free.size());
        List<Doctor> out = new ArrayList<>(need);
        for (int i = 0; i < need; i++) {
            out.add(free.get((offset + i) % free.size()));
        }
        return out;
    }

    /** 写一条在岗班（草稿态）。 */
    private CallResult upsert(BizSimProperties.DutyDoctor.Dept dept, int scope, Doctor doc, LocalDate date) {
        ObjectNode body = mapper.createObjectNode();
        body.put("scheduleDate", date.toString());
        body.put("orgType", 1);
        body.put("orgId", dept.getDeptId());
        body.put("employeeId", doc.id());
        body.put("shiftId", dept.getShiftId());
        body.put("dutyStatus", DUTY_WORK);
        body.put("attendMode", ATTEND_ON_SITE);
        body.put("clinicFlag", 0);
        body.put("scope", scope);
        return http.post("/system/staffSchedule/staffScheduleUpsert", writerSession().token(), body.toString());
    }

    /** 整周提交 / 审核发布：按科室批量流转，0 行可流转时后端提示「本周没有待处理」，属幂等命中。 */
    private Map<String, Object> weekAction(String path, BizSimProperties.DutyDoctor.Dept dept,
                                           LocalDate weekStart, int scope, RoleSession session) {
        ObjectNode body = mapper.createObjectNode();
        body.put("orgType", 1);
        body.put("orgId", dept.getDeptId());
        body.put("weekStart", weekStart.toString());
        body.put("scope", scope);
        CallResult r = http.post(path, session.token(), body.toString());
        Map<String, Object> out = new LinkedHashMap<>();
        if (r.bizCode() == 200) {
            out.put("ok", true);
            out.put("message", "成功");
        } else {
            out.put("ok", false);
            out.put("message", "未成功：" + r.message());
        }
        return out;
    }

    // ───────────────────────── 会话 ─────────────────────────

    /** 写班会话：科室排班员 10038（data_scope=3 本科室，录班归口岗）。 */
    private RoleSession writerSession() {
        return session("10038", cfg.getWriterUsername(), 0);
    }

    /** 审核会话：系统管理员 10012，岗位排班审核豁免。 */
    private RoleSession auditorSession() {
        return session("10012", cfg.getAuditorUsername(), 0);
    }

    /** 只读查询会话：复用管理员登录态，可查全院在岗行。 */
    private RoleSession readerSession() {
        return session("10012", cfg.getAuditorUsername(), 0);
    }

    /**
     * 登录并切到指定岗位；deptId<=0 时按 postList 里该角色的第一条岗位定科室。
     * 10012 管理员不切岗，只取 base token 用于查询。
     */
    private RoleSession session(String roleCode, String username, long deptId) {
        String key = roleCode + "@" + deptId + ":" + username;
        RoleSession cached = sessions.get(key);
        if (cached != null) {
            return cached;
        }
        var base = auth.login(username, props.getPassword());
        long target = deptId;
        if ("10012".equals(roleCode)) {
            RoleSession s = new RoleSession(roleCode, base.token(), roleCode, base.deptId(), 0, username);
            sessions.put(key, s);
            return s;
        }
        if (target <= 0) {
            for (AuthClient.PostRef ref : auth.postList(base.token())) {
                if (roleCode.equals(ref.roleCode())) {
                    target = ref.deptId();
                    break;
                }
            }
        }
        if (target <= 0) {
            target = base.deptId() > 0 ? base.deptId() : 0;
        }
        var switched = auth.switchPost(base.token(), roleCode, target);
        long empId = 0;
        String name = username;
        CallResult cur = http.get("/system/employee/current", switched.token());
        if (cur.bizCode() == 200) {
            empId = cur.data().path("id").asLong(0);
            String empName = cur.data().path("empName").asText("");
            if (!empName.isBlank()) {
                name = empName;
            }
        }
        RoleSession s = new RoleSession(roleCode, switched.token(), roleCode, target, empId, name);
        sessions.put(key, s);
        log.info("岗位已就绪：{}（{}@{}, 员工 {}）", name, roleCode, target, empId);
        return s;
    }

    // ───────────────────────── 小工具 ─────────────────────────

    /** 品种域码 → StaffScheduleScopeEnum.code。 */
    private int scopeOf(String scope) {
        if ("ER".equalsIgnoreCase(scope)) {
            return SCOPE_ER;
        }
        if ("STAFF".equalsIgnoreCase(scope)) {
            return SCOPE_STAFF;
        }
        return SCOPE_OPD;
    }

    private Map<String, Object> result(int code, String message) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", code);
        if (message != null) {
            out.put("message", message);
        }
        return out;
    }

    /** 在岗人员记录。 */
    record Doctor(long id, String name) {
    }
}
