package com.cs.simlab.biz.journey;

import com.cs.simlab.biz.auth.AuthClient;
import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 岗位会话池：一个别名（cashier/triage/doctor/pharmacist/lab）对应一组已切换好的 token。
 *
 * <p>全链路一次就诊要跨五个岗位，靠一个 admin 账号走不完——权限是按岗位发下去的，
 * 收费员没有医生站的 edit，护士也没有药房的 dispensing。所以这里按配置逐个账号登录、
 * 在自己名下的岗位清单里挑中对应角色，切好之后整轮复用，不再重复登录。
 *
 * <p>系统管理员（10012）是只读身份：登录即到岗，没有可切的岗位，也不接业务写操作。
 * 造数里出现的「登记/开单/入库」一律落到真实岗位，缺岗位就空着让 403 暴露，不拿管理员代做。
 */
public final class RolePool {

    private static final Logger log = LoggerFactory.getLogger(RolePool.class);

    /** 系统管理员角色码：只读身份，登录即到岗，不参与岗位切换与业务写操作。 */
    public static final String ADMIN_ROLE_CODE = "10012";

    /** 别名 → 角色码。收费员 10015（挂号收费同窗）、前台导诊 10018（只建档指引）、分诊护士 10020、医生 10013、药剂师 10016、检验技师 10022、检查技师 10023。 */
    public static final Map<String, String> ROLE_CODES = Map.ofEntries(
            Map.entry("admin", ADMIN_ROLE_CODE),
            Map.entry("cashier", "10015"),
            // 挂号写权限 opd:appointments:add 只授给了收费员；前台导诊(10018) 明确「不挂号、不收费」
            Map.entry("registrar", "10015"),
            Map.entry("triage", "10020"),
            Map.entry("doctor", "10013"),
            Map.entry("doctor2", "10013"),
            Map.entry("doctor3", "10013"),
            Map.entry("doctor4", "10013"),
            Map.entry("respdoc", "10013"),
            Map.entry("pharmacist", "10016"),
            Map.entry("warehouse", "10047"),
            // 物资库管员(10048)：耗材建批、补货、科室领用，采购巡检的耗材到货走这个岗位
            Map.entry("supplies", "10048"),
            Map.entry("clinical", "10024"),
            Map.entry("itadmin", "10043"),
            Map.entry("hr", "10045"),
            Map.entry("lab", "10022"),
            Map.entry("bloodbank", "10022"),
            Map.entry("medtech", "10017"),
            Map.entry("nurse", "10014"),
            Map.entry("nurse2", "10014"),
            Map.entry("assetnurse", "10014"),
            Map.entry("headnurse", "10021"),
            Map.entry("asset", "10049"),
            Map.entry("inspection", "10023"),
            Map.entry("scheduler", "10038"),
            // 麻醉医师：ipd:surgery:add/edit/delete 与 ipd:anesthesia:* 都在这个岗位，手术室链路靠它
            Map.entry("anesthesia", "10041"),
            Map.entry("surgerynurse", "10042"),
            // 普通外科主诊医师：主刀与申请同一个人时用（手术分级授权在医务科台账）
            Map.entry("surgeon", "10013"),
            // 急诊动线两个岗位：分诊护士(10054) 管登记/复评/交班，急诊医生(10019) 管接诊与转归。
            // 两个角色都是本科室数据范围，跨科登记会被 HIS 判越权。
            Map.entry("ertriage", "10054"),
            Map.entry("erdoctor", "10019"),
            Map.entry("radiodoc", "10030"),
            Map.entry("radioaudit", "10030"),
            Map.entry("outpatient", "10035"),
            // 医保结算员：预结算/正式结算/报盘/撤销都要 finance:insurance:edit|delete，收费员没有这几个码
            Map.entry("insurance", "10027"),
            // 营养师：膳食方案接收/退回、订餐生成与配餐签收、营养会诊应答、营养指标生成都只授给 10031，
            // 而且是全院数据范围——营养科管全院各病区的饭，不能像护士那样限本科室。
            Map.entry("nutritionist", "10031"));

    private final Map<String, List<RoleSession>> byRole = new LinkedHashMap<>();
    private final Map<String, Integer> cursor = new LinkedHashMap<>();
    /** 科室 → 本科室门诊分诊护士会话；分诊护士是本科室数据范围，跨科分诊会被 HIS 拒。 */
    private final Map<Long, RoleSession> triageByDept = new LinkedHashMap<>();
    /** 科室 → 本科室排班员会话；排班员是 data_scope=3，只能给本科室开班。 */
    private final Map<Long, RoleSession> schedulerByDept = new LinkedHashMap<>();
    /** 科室 → 本科室护理会话（护士/护士长），登记入院、写病案首页这些要用。 */
    private final Map<Long, RoleSession> wardNurseByDept = new LinkedHashMap<>();
    /** 补登失败过的科室：HIS 不认这个账号就别每个病区都去撞一次。 */
    private final java.util.Set<Long> wardNurseMissed = new java.util.LinkedHashSet<>();
    /** 建池时留一份引用：病区护理会话是后面按科室才补登的，不能在 build 里一次性全登一遍。 */
    private BizSimProperties props;
    private JsonHttp http;
    private AuthClient auth;
    private PostDirectory directory;

    public static RolePool build(BizSimProperties props, JsonHttp http, AuthClient auth,
                                 List<BizSimProperties.Journey.Dept> rosterDepts) {
        RolePool pool = new RolePool();
        List<BizSimProperties.Account> accounts = props.getAccounts();
        if (accounts.isEmpty()) {
            // 没配多账号时退回单账号：能跑的步骤照跑，缺权限的步骤会以 403 的形式暴露在看板上
            accounts = List.of(defaultAdmin(props));
        }
        java.util.Set<String> logged = new java.util.LinkedHashSet<>();
        // 配置里的账号是快照：人调岗、离职之后就对不上了，登录失败时回 HIS 查一次当前在岗的人
        PostDirectory dir = props.isDirectoryFill()
                ? new PostDirectory(http, auth, props.getUsername(), props.getPassword()) : null;
        pool.props = props;
        pool.http = http;
        pool.auth = auth;
        pool.directory = dir;
        for (BizSimProperties.Account acc : accounts) {
            String role = acc.getRole() == null ? "admin" : acc.getRole();
            String roleCode = acc.getRoleCode() == null ? ROLE_CODES.get(role) : acc.getRoleCode();
            String pwd = acc.getPassword() == null || acc.getPassword().isBlank()
                    ? props.getPassword() : acc.getPassword();
            try {
                RoleSession s = loginWithFallback(http, auth, dir, acc.getUsername(), pwd, role, roleCode, acc.getDeptId());
                pool.byRole.computeIfAbsent(role, k -> new ArrayList<>()).add(s);
                logged.add(role + "@" + acc.getUsername());
                if ("10020".equals(roleCode)) {
                    pool.triageByDept.putIfAbsent(s.deptId(), s);
                }
                log.info("岗位已就绪：{} {}（{}@{}, 员工 {}）", role, s.realName(), s.roleCode(), s.deptId(), s.employeeId());
            } catch (Exception e) {
                log.warn("岗位 {}（{}）登录/切岗失败：{}", role, acc.getUsername(), e.getMessage());
            }
        }
        pool.buildClinics(props, http, auth, dir, logged, rosterDepts);
        return pool;
    }

    /**
     * 按门诊排班矩阵补会话：每个科室一名分诊护士、每个出诊单元一名医生。
     *
     * <p>这些账号不写在 accounts 里，而是跟排班矩阵一起维护——科室一加，账号跟着加，
     * 不会出现「排了班但没人能叫号」的半截状态。
     */
    private void buildClinics(BizSimProperties props, JsonHttp http, AuthClient auth, PostDirectory dir,
                              java.util.Set<String> logged, List<BizSimProperties.Journey.Dept> rosterDepts) {
        List<BizSimProperties.Journey.Dept> depts = rosterDepts == null || rosterDepts.isEmpty()
                ? props.getJourney().getDepts() : rosterDepts;
        for (BizSimProperties.Journey.Dept dept : depts) {
            String pwd = props.getPassword();
            if (dept.getTriageUsername() != null && !dept.getTriageUsername().isBlank()
                    && logged.add("triage@" + dept.getTriageUsername())) {
                try {
                    RoleSession s = loginWithFallback(http, auth, dir, dept.getTriageUsername(), pwd,
                            "triage", "10020", dept.getId());
                    byRole.computeIfAbsent("triage", k -> new ArrayList<>()).add(s);
                    triageByDept.putIfAbsent(dept.getId(), s);
                    log.info("分诊护士已就绪：{}（{}@{})", s.realName(), dept.getName(), dept.getId());
                } catch (Exception e) {
                    log.warn("分诊护士 {}（{}）登录/切岗失败：{}", dept.getTriageUsername(), dept.getName(), e.getMessage());
                }
            }
            // 每个科室自己的排班员：HIS 的科室排班员是本科室数据范围，跨科建班会被拒。
            String schedUser = dept.getSchedulerUsername();
            String schedKey = "scheduler@" + dept.getId() + "@" + schedUser;
            if (schedUser != null && !schedUser.isBlank() && logged.add(schedKey)) {
                try {
                    RoleSession s = loginWithFallback(http, auth, dir, schedUser, pwd, "scheduler", "10038", dept.getId());
                    byRole.computeIfAbsent("scheduler", k -> new ArrayList<>()).add(s);
                    schedulerByDept.putIfAbsent(dept.getId(), s);
                    log.info("科室排班员已就绪：{}（{}@{})", s.realName(), dept.getName(), dept.getId());
                } catch (Exception e) {
                    log.warn("科室排班员 {}（{}）登录/切岗失败：{}", schedUser, dept.getName(), e.getMessage());
                }
            }
            for (BizSimProperties.Journey.Clinic c : dept.getClinics()) {
                String user = c.getUsername();
                if (user == null || user.isBlank() || !logged.add("doctor@" + user)) {
                    continue;
                }
                try {
                    RoleSession s = loginWithFallback(http, auth, dir, user, pwd, "doctor", "10013", dept.getId());
                    byRole.computeIfAbsent("doctor", k -> new ArrayList<>()).add(s);
                    log.info("出诊医生已就绪：{}（{}）", s.realName(), dept.getName());
                } catch (Exception e) {
                    log.warn("出诊医生 {}（{}）登录/切岗失败：{}", user, dept.getName(), e.getMessage());
                }
            }
        }
    }

    /**
     * 先按配置的账号登录；登不上（离职、停用、岗位被撤）就回 HIS 查同角色同科室当前在岗的人再试一次。
     *
     * <p>配置里没写账号的岗位也走这里：按角色码 + 科室从 HIS 取第一个在职的人。
     * 补不上就抛原来的异常，由调用方记一条 warn —— 一个岗位空着，比拿错人顶出 403 干净。
     */
    private static RoleSession loginWithFallback(JsonHttp http, AuthClient auth, PostDirectory dir,
                                                 String username, String password, String role,
                                                 String roleCode, Long deptId) {
        if (username == null || username.isBlank()) {
            if (dir == null) {
                throw new IllegalStateException("未配账号，且已关闭自动补位");
            }
            String filled = dir.findUsername(roleCode, deptId, null);
            if (filled == null) {
                throw new IllegalStateException("未配账号，HIS 里也没有在岗的 " + roleCode);
            }
            log.info("岗位 {} 未配账号，按角色码 {} 从 HIS 取到 {}（科室 {}）", role, roleCode, filled, deptId);
            return loginAs(http, auth, filled, password, role, roleCode, deptId);
        }
        try {
            return loginAs(http, auth, username, password, role, roleCode, deptId);
        } catch (RuntimeException first) {
            String filled = dir == null ? null : dir.findUsername(roleCode, deptId, username);
            if (filled == null) {
                throw first;
            }
            RoleSession s = loginAs(http, auth, filled, password, role, roleCode, deptId);
            log.warn("岗位 {}（{}）登录/切岗失败（{}），改用 HIS 当前在岗的 {}",
                    role, username, first.getMessage(), filled);
            return s;
        }
    }

    private static BizSimProperties.Account defaultAdmin(BizSimProperties props) {
        BizSimProperties.Account a = new BizSimProperties.Account();
        a.setRole("admin");
        a.setUsername(props.getUsername());
        a.setPassword(props.getPassword());
        return a;
    }

    private static RoleSession loginAs(JsonHttp http, AuthClient auth, String username, String password,
                                       String role, String roleCode, Long deptId) {
        var base = auth.login(username, password);
        // /auth/info 只返回 userId，没有员工工号；发药/检查这些入参要的员工号由后端按 token 认，
        // 这里不再强求工号，姓名留着填 sampleBy/receiveBy 这类文本字段。
        String name = "";
        CallResult info = http.get("/auth/info", base.token());
        if (info.bizCode() == 200) {
            name = info.data().path("realName").asText("");
        }
        // 系统管理员只有 10012 一个岗位：登录即到岗，没有可切的岗位。
        // 拿 admin 去 postList/switchPost 只会造出一串没有业务含义的切岗记录。
        if (ADMIN_ROLE_CODE.equals(roleCode)) {
            long dept = deptId == null ? -1 : deptId;
            if (dept <= 0) {
                dept = base.deptId() > 0 ? base.deptId()
                        : (info.bizCode() == 200 ? info.data().path("deptId").asLong(0) : 0);
            }
            long emp = 0;
            CallResult cur = http.get("/system/employee/current", base.token());
            if (cur.bizCode() == 200) {
                emp = cur.data().path("id").asLong(0);
                String empName = cur.data().path("empName").asText("");
                if (!empName.isBlank()) {
                    name = empName;
                }
            }
            return new RoleSession(role, base.token(), ADMIN_ROLE_CODE, dept, emp, name);
        }
        long targetDept = deptId == null ? -1 : deptId;
        if (targetDept <= 0) {
            for (AuthClient.PostRef ref : auth.postList(base.token())) {
                if (roleCode.equals(ref.roleCode())) {
                    targetDept = ref.deptId();
                    break;
                }
            }
        }
        if (targetDept <= 0) {
            targetDept = base.deptId() > 0 ? base.deptId() : info.data().path("deptId").asLong(0);
        }
        var switched = auth.switchPost(base.token(), roleCode, targetDept);
        // /auth/info 只到 userId，工号要从员工档案取：证书签发、检验/检查签字都要「员工」这一维
        long empId = 0;
        CallResult cur = http.get("/system/employee/current", switched.token());
        if (cur.bizCode() == 200) {
            empId = cur.data().path("id").asLong(0);
            String empName = cur.data().path("empName").asText("");
            if (!empName.isBlank()) {
                name = empName;
            }
        }
        return new RoleSession(role, switched.token(), roleCode, targetDept, empId, name);
    }

    public List<RoleSession> all(String role) {
        return byRole.getOrDefault(role, List.of());
    }

    /** 取一个该岗位的会话（多账号时轮转）；没有该岗位返回 null，由调用方记一次「缺岗位」。 */
    public synchronized RoleSession one(String role) {
        List<RoleSession> list = byRole.get(role);
        if (list == null || list.isEmpty()) {
            return null;
        }
        int i = cursor.merge(role, 1, Integer::sum);
        return list.get(Math.floorMod(i, list.size()));
    }

    public boolean has(String role) {
        return !byRole.getOrDefault(role, List.of()).isEmpty();
    }

    public Map<String, Object> snapshot() {
        Map<String, Object> m = new LinkedHashMap<>();
        byRole.forEach((role, list) -> m.put(role,
                list.stream().map(s -> s.realName() + "@" + s.deptId() + "(" + s.roleCode() + ")").toList()));
        return m;
    }

    /** 医生岗位必须与排班医生同科室，否则叫号/接诊会落到别的科室队列上。 */
    public RoleSession doctorByDept(long deptId) {
        for (RoleSession s : doctors()) {
            if (s.deptId() == deptId) {
                return s;
            }
        }
        return null;
    }

    /** 按姓名找这位排班医生的会话：接诊必须由号主医生本人叫号。 */
    public RoleSession doctorNamed(long deptId, String doctorName) {
        List<RoleSession> list = doctors();
        for (RoleSession s : list) {
            if (s.deptId() == deptId && !doctorName.isBlank() && doctorName.equals(s.realName())) {
                return s;
            }
        }
        return doctorByDept(deptId);
    }

    /** 按员工工号找医生会话：办理名下草稿必须是经治医生本人，不能拿别的医生顶。 */
    public RoleSession doctorByEmployeeId(long employeeId) {
        if (employeeId <= 0) {
            return null;
        }
        for (RoleSession s : doctors()) {
            if (s.employeeId() == employeeId) {
                return s;
            }
        }
        return null;
    }

    /** 本科室分诊护士；没有则返回 null（由调用方记「缺岗位」，不要拿别科的分诊护士顶）。 */
    public RoleSession triageFor(long deptId) {
        RoleSession s = triageByDept.get(deptId);
        if (s != null) {
            return s;
        }
        for (RoleSession r : all("triage")) {
            if (r.deptId() == deptId) {
                return r;
            }
        }
        return null;
    }

    /** 本科室排班员；没有则返回 null（由调用方决定用全院兜底账号还是干脆不开班）。 */
    public RoleSession schedulerFor(long deptId) {
        RoleSession s = schedulerByDept.get(deptId);
        if (s != null) {
            return s;
        }
        for (RoleSession r : all("scheduler")) {
            if (r.deptId() == deptId) {
                return r;
            }
        }
        return null;
    }

    /**
     * 病区经办人：本科室的护士（10014）或护士长（10021）。
     *
     * <p>入院/出院/病案首页这些写接口挂的是护理岗的权限码（护士站办入出院），系统管理员不承担业务操作，
     * 拿 admin 代做只会把「谁办的入院」记错人。池里没有本科室护理会话时，按 nurse-roster 配的
     * 本科室护士长账号补登一个；补不上返回 null，由调用方记「缺岗位」，不拿管理员或别科护士顶。
     */
    public RoleSession wardNurseFor(long deptId) {
        if (deptId <= 0) {
            return null;
        }
        for (List<RoleSession> list : byRole.values()) {
            for (RoleSession s : list) {
                if (s.deptId() == deptId
                        && ("10014".equals(s.roleCode()) || "10021".equals(s.roleCode()))) {
                    return s;
                }
            }
        }
        if (props == null || auth == null) {
            return null;
        }
        synchronized (wardNurseByDept) {
            RoleSession cached = wardNurseByDept.get(deptId);
            if (cached != null) {
                return cached;
            }
            if (wardNurseMissed.contains(deptId)) {
                return null;
            }
            String user = props.getNurseRoster().getHeadNurses().get(String.valueOf(deptId));
            try {
                RoleSession s = null;
                if (user != null && !user.isBlank()) {
                    s = loginAs(http, auth, user, props.getPassword(), "headnurse", "10021", deptId);
                } else if (directory != null) {
                    String filled = directory.findUsername("10014", deptId, null);
                    if (filled != null && !filled.isBlank()) {
                        s = loginAs(http, auth, filled, props.getPassword(), "nurse", "10014", deptId);
                    }
                }
                if (s == null) {
                    wardNurseMissed.add(deptId);
                    log.warn("科室 {} 没有可用的护士/护士长账号，该科室的住院造数跳过", deptId);
                    return null;
                }
                byRole.computeIfAbsent(s.role(), k -> new ArrayList<>()).add(s);
                wardNurseByDept.put(deptId, s);
                log.info("病区护理岗位已就绪：{}（科室 {}，角色 {}）", s.realName(), deptId, s.roleCode());
                return s;
            } catch (Exception e) {
                wardNurseMissed.add(deptId);
                log.warn("科室 {} 护理岗位登录/切岗失败：{}", deptId, e.getMessage());
                return null;
            }
        }
    }

    /** 挂号台：收费员（10015，data_scope=1 全院，挂号与收费同窗），与分诊护士分开配。 */
    public RoleSession registrar() {
        RoleSession s = one("registrar");
        return s != null ? s : one("cashier");
    }

    /**
     * 本科室护士长（10021）。
     *
     * <p>营养会诊的「发起」只授给护士长：护士能登记筛查，但把患者推到营养科会诊这一步是护士长的活儿，
     * 拿护士的 token 调 {@code ipd:nutrition:consultApply} 会被 HIS 判 403。缺岗位返回 null，
     * 由调用方记一条缺岗位，不拿医生或管理员顶。
     */
    public RoleSession headNurseFor(long deptId) {
        if (deptId <= 0) {
            return null;
        }
        for (List<RoleSession> list : byRole.values()) {
            for (RoleSession s : list) {
                if (s.deptId() == deptId && "10021".equals(s.roleCode())) {
                    return s;
                }
            }
        }
        if (props == null || auth == null) {
            return null;
        }
        synchronized (wardNurseByDept) {
            String user = props.getNurseRoster().getHeadNurses().get(String.valueOf(deptId));
            if (user == null || user.isBlank()) {
                return null;
            }
            try {
                RoleSession s = loginAs(http, auth, user, props.getPassword(), "headnurse", "10021", deptId);
                byRole.computeIfAbsent("headnurse", k -> new ArrayList<>()).add(s);
                log.info("护士长岗位已就绪：{}（科室 {}）", s.realName(), deptId);
                return s;
            } catch (Exception e) {
                log.warn("科室 {} 护士长登录/切岗失败：{}", deptId, e.getMessage());
                return null;
            }
        }
    }

    /** 营养师会话（10031，全院数据范围）：营养科侧所有动作都用它。 */
    public RoleSession nutritionist() {
        return one("nutritionist");
    }

    /** 所有医生会话（10013）：按角色码取，不看别名——矩阵里一个科室一位医生，别名是批量冒出来的。 */
    public List<RoleSession> allDoctors() {
        return doctors();
    }

    /** 所有医生会话：按角色码取，不看别名——矩阵里一个科室一位医生，别名是批量冒出来的。 */
    private List<RoleSession> doctors() {
        List<RoleSession> list = new ArrayList<>();
        for (List<RoleSession> sessions : byRole.values()) {
            for (RoleSession s : sessions) {
                if ("10013".equals(s.roleCode())) {
                    list.add(s);
                }
            }
        }
        return list;
    }
}
