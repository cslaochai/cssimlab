package com.cs.simlab.biz.journey;

import com.cs.simlab.common.util.SimRand;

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

    /** 启动时从 HIS 目录补登的护士账号上限（一个科室先来一个）。 */
    private static final int NURSE_WARM_LIMIT = 8;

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
            // 第二位检验技师：HIS 不允许报告医师自己审核自己的检验报告，录入与审核必须两个人
            Map.entry("lab2", "10022"),
            Map.entry("bloodbank", "10022"),
            Map.entry("medtech", "10017"),
            Map.entry("nurse", "10014"),
            // 门诊输液护士(10056)：门诊输液站的 medtech:infusion:* 归它（sql610 重建 46/10056；
            // 分诊护士 10020、治疗室护士 10057、住院护士 10014 都没有这个码）
            Map.entry("infusionnurse", "10056"),
            Map.entry("nurse2", "10014"),
            Map.entry("assetnurse", "10014"),
            Map.entry("headnurse", "10021"),
            Map.entry("asset", "10049"),
            Map.entry("inspection", "10023"),
            // 第二位检查技师：非放射项目的检查报告也要两个人（录入 ≠ 审核）
            Map.entry("inspection2", "10023"),
            // 心电/超声工作站的签到采集只授给医技人员
            Map.entry("ecginsp", "10017"),
            Map.entry("scheduler", "10038"),
            // 麻醉医师：ipd:surgery:add/edit/delete 与 ipd:anesthesia:* 都在这个岗位，手术室链路靠它
            Map.entry("anesthesia", "10041"),
            Map.entry("surgerynurse", "10042"),
            // 手术室调度（10055）：ipd:surgery:schedule/confirm 的唯一持有岗位，排台与定版走它。
            // 2026-12-17 起这两枚码从手术室护士(10042)收回，护士仍保留术前核对/开台/收台。
            Map.entry("ordispatch", "10055"),
            // 医务科管理员（10036，全院数据范围）：手术审批（ipd:surgery:approve）只授给医务科与科主任
            Map.entry("approver", "10036"),
            // 普通外科主诊医师：主刀与申请同一个人时用（手术分级授权在医务科台账）
            Map.entry("surgeon", "10013"),
            // 急诊动线两个岗位：分诊护士(10054) 管登记/复评/交班，急诊医生(10019) 管接诊与转归。
            // 两个角色都是本科室数据范围，跨科登记会被 HIS 判越权。
            Map.entry("ertriage", "10054"),
            Map.entry("erdoctor", "10019"),
            Map.entry("radiodoc", "10030"),
            Map.entry("radioaudit", "10030"),
            // 放射报告终审签发（第三个人，不能是书写或初审的人）
            Map.entry("radiopub", "10030"),
            // 检查诊断医师（10063）：功能科（心电/骨密度/TCD）、眼科（眼底照相）、呼吸内科（PPD）的
            // 通用检查报告书写与审核都落在这个岗位——「检查站」的 audit 码按执行科室配人，
            // 一、二级科室不再各自建一个诊断岗。
            Map.entry("insdoc", "10063"),
            Map.entry("insaudit", "10063"),
            // 心电工作站：采集归功能科医技人员(10017)，测量/报告/审核归检查诊断医师(10063)
            Map.entry("ecgdoc", "10063"),
            Map.entry("ecgaudit", "10063"),
            // 超声诊断医师（10060）：彩超报告走通用检查站，签字的必须是超声医学科自己的诊断医师
            Map.entry("usdoc", "10060"),
            Map.entry("usaudit", "10060"),
            Map.entry("outpatient", "10035"),
            // 公卫医师（10032，全院数据范围）：出院随访任务的开始/完成（inpatient:followup:edit），
            // 完成随访时 HIS 自动发放满意度问卷
            Map.entry("followup", "10032"),
            // 医保结算员：预结算/正式结算/报盘/撤销都要 finance:insurance:edit|delete，收费员没有这几个码
            Map.entry("insurance", "10027"),
            // 营养师：膳食方案接收/退回、订餐生成与配餐签收、营养会诊应答、营养指标生成都只授给 10031，
            // 而且是全院数据范围——营养科管全院各病区的饭，不能像护士那样限本科室。
            Map.entry("nutritionist", "10031"),
            // 体检中心：登记/改单/录一般检查结果是「体检中心前台」(10053) 的权限，
            // 总检提交与终检签发是医生岗 10013（必须同科室、且总检与终检不能同一个人）。
            Map.entry("checkup", "10053"),
            Map.entry("checkupdoc", "10013"),
            Map.entry("checkupaudit", "10013"),
            // 病案质控员（10026，病案室）：归档核验/封存、编码池分配-提交-审核、借阅复印审批全在这一个岗位；
            // 病案编码员(10025) 只有 list 没有 add/edit，实际点不动「提交编码」，所以编码动作也走 10026。
            Map.entry("coder", "10026"),
            Map.entry("codeaudit", "10026"),
            // 统计上报员（10051）：病案统计上报的生成/报出/作废
            Map.entry("stat", "10051"));

    private final Map<String, List<RoleSession>> byRole = new LinkedHashMap<>();
    /** 科室 → 本科室门诊分诊护士会话；分诊护士是本科室数据范围，跨科分诊会被 HIS 拒。 */
    private final Map<Long, RoleSession> triageByDept = new LinkedHashMap<>();
    /** 科室 → 本科室排班员会话；排班员是 data_scope=3，只能给本科室开班。 */
    private final Map<Long, RoleSession> schedulerByDept = new LinkedHashMap<>();
    /** 科室 → 本科室检查诊断医师会话（检查报告签字用）。 */
    private final Map<Long, RoleSession> insAuditorByDept = new LinkedHashMap<>();
    /** 补不上检查诊断医师的科室：同一科室只提示一次，别每张单都去撞登录。 */
    private final java.util.Set<Long> insAuditorMissed = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** 检查报告签字医师的角色码优先级：通用检查诊断医师 → 超声诊断医师 → 放射诊断医师。 */
    private static final List<String> INSPECTION_DOCTOR_ROLE_CODES = List.of("10063", "10060", "10030");
    /** 科室 → 本科室护理会话（护士/护士长），登记入院、写病案首页这些要用。 */
    private final Map<Long, RoleSession> wardNurseByDept = new LinkedHashMap<>();
    /** 科室 → 按需补登的本科室医师会话（慢特病申请等低频医生动作）。 */
    private final Map<Long, RoleSession> doctorFilledByDept = new LinkedHashMap<>();
    /** 补登失败过的科室：HIS 不认这个账号就别每个业务轮次都去撞一次。 */
    private final java.util.Set<Long> wardNurseMissed = new java.util.LinkedHashSet<>();
    private final java.util.Set<Long> doctorMissed = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** 补登医师会话失败的科室：同一科室只提示一次。 */
    private final java.util.Set<Long> noDoctorSaid = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** 急诊号主临时登录失败的重试截止时间：避免同一离职/锁号医生被每轮逐单重复登录。 */
    private final java.util.Map<Long, Long> erOwnerLoginRetryAt = new java.util.concurrent.ConcurrentHashMap<>();
    /** 建池时留一份引用：病区护理会话是后面按科室才补登的，不能在 build 里一次性全登一遍。 */
    private BizSimProperties props;
    private JsonHttp http;
    private AuthClient auth;
    private PostDirectory directory;
    /** HIS 库直读的人员目录（权威口径）：配了 his-db 才非空，所有账号先过它验在岗。 */
    private HisDbDirectory hisDb;
    /** HIS 全量账号 + 在职员工快照（启动时拉一次）。 */
    private UserDirectory userDirectory;
    /** token → 账号名：会话过期要重登时，得知道当时是拿哪个账号登的。 */
    private final Map<String, String> userByToken = new java.util.concurrent.ConcurrentHashMap<>();
    /** 账号 → 密码：各账号不一定同一个密码，重登要用原来的那个。 */
    private final Map<String, String> pwdOf = new java.util.concurrent.ConcurrentHashMap<>();
    /** token → 登录时刻：会话放了几个小时会被 HIS 判过期，动作前先看一眼新旧。 */
    private final Map<String, Long> loginAtByToken = new java.util.concurrent.ConcurrentHashMap<>();

    public static RolePool build(BizSimProperties props, JsonHttp http, AuthClient auth,
                                 List<BizSimProperties.Journey.Dept> rosterDepts) {
        RolePool pool = new RolePool();
        List<BizSimProperties.Account> accounts = props.getAccounts();
        if (accounts.isEmpty()) {
            // 没配多账号时退回单账号：能跑的步骤照跑，缺权限的步骤会以 403 的形式暴露在看板上
            accounts = List.of(defaultAdmin(props));
        }
        java.util.Set<String> logged = new java.util.LinkedHashSet<>();
        // 先拿 HIS 库只读目录：谁在岗、岗位什么时候到期、账号叫什么，一条 SQL 说完。
        // 账号/员工目录与「配置账号是否还有效」都先问它，再退接口。
        HisDbDirectory db = HisDbDirectory.from(props);
        // 第二件事：把 HIS 的人员目录拉下来缓存——库直读优先，连不上才走 /system/user|employee 分页接口。
        UserDirectory dir = UserDirectory.load(http, auth, props.getUsername(), props.getPassword(), db);
        // 配置里的账号是快照：人调岗、离职之后就对不上了，登录失败时回 HIS 查一次当前在岗的人
        PostDirectory postDir = props.isDirectoryFill()
                ? new PostDirectory(http, auth, props.getUsername(), props.getPassword(), HisDbDirectory.from(props)) : null;
        pool.props = props;
        pool.http = http;
        pool.auth = auth;
        pool.directory = postDir;
        pool.hisDb = db;
        pool.userDirectory = dir;
        for (BizSimProperties.Account acc : accounts) {
            String role = acc.getRole() == null ? "admin" : acc.getRole();
            String roleCode = acc.getRoleCode() == null ? ROLE_CODES.get(role) : acc.getRoleCode();
            String pwd = acc.getPassword() == null || acc.getPassword().isBlank()
                    ? props.getPassword() : acc.getPassword();
            try {
                RoleSession s = pool.loginWithFallback(acc.getUsername(), pwd, role, roleCode, acc.getDeptId());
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
        pool.buildClinics(props, http, auth, postDir, logged, rosterDepts);
        pool.warmNeverLoggedNurses();
        return pool;
    }

    /**
     * 把 HIS 里「有账号、却从没登录过」的护士挑几位登进来。
     *
     * <p>补员的护士号是仿真自己造的，造完没人登，用户管理里就是一片「最近登录 = 空」。
     * 这里按科室各取一名补登进护理岗位池，之后 {@code one("nurse")} / {@code wardNurseFor}
     * 随机分派时就会落到真人名下，登录记录与业务单据也跟着有了归属。
     *
     * <p>上限 {@value #NURSE_WARM_LIMIT} 位（一个科室先来一个）：开局登录是重请求（查库 + 签发 JWT + 写日志），
     * 不能把整个花名册一次登完；HIS 不可用时整段跳过，不影响链接本身。
     */
    private void warmNeverLoggedNurses() {
        if (props == null || !props.isDirectoryFill() || userDirectory == null || userDirectory.isEmpty()) {
            return;
        }
        int ok = 0;
        for (UserDirectory.Staff s : userDirectory.nursesNeverLogged(NURSE_WARM_LIMIT)) {
            try {
                RoleSession rs = remember(
                        loginAs(s.userName(), props.getPassword(), "nurse", "10014", s.deptId()),
                        s.userName(), props.getPassword());
                byRole.computeIfAbsent("nurse", k -> new ArrayList<>()).add(rs);
                ok++;
                log.info("目录补登护士：{}（{}@{}）", s.empName(), s.userName(), s.deptId());
            } catch (Exception e) {
                log.warn("护士账号 {} 补登失败：{}", s.userName(), e.getMessage());
            }
        }
        if (ok > 0) {
            log.info("HIS 账号目录补登完成：{} 个此前从未登录的护士账号已进入护理岗位池", ok);
        }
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
                    RoleSession s = loginWithFallback(dept.getTriageUsername(), pwd, "triage", "10020", dept.getId());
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
                    RoleSession s = loginWithFallback(schedUser, pwd, "scheduler", "10038", dept.getId());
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
                    RoleSession s = loginWithFallback(user, pwd, "doctor", "10013", dept.getId());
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
    private RoleSession loginWithFallback(String username, String password, String role,
                                          String roleCode, Long deptId) {
        // 进登录之前先问 HIS 库一句「这个号现在还在岗吗」：离职、停岗、岗位过期的人一律不试，
        // 直接换成本科室同角色在岗的人——配置写的是快照，库才是事实。
        String user = username;
        if (user != null && !user.isBlank() && hisDb != null && hisDb.available()
                && !hisDb.isActiveAccount(user)) {
            String filled = resolveActive(roleCode, deptId, user);
            if (filled != null) {
                log.warn("配置账号 {} 在 HIS 已不在岗（离职/停岗/岗位过期），改用 {}（{}@{}）",
                        user, filled, roleCode, deptId);
                user = filled;
            } else {
                log.warn("配置账号 {} 在 HIS 已不在岗，且没有同角色在岗的人可顶（{}@{）",
                        user, roleCode, deptId);
                user = null;
            }
        }
        if (user == null || user.isBlank()) {
            if (directory == null && (hisDb == null || !hisDb.available())) {
                throw new IllegalStateException("未配账号，且已关闭自动补位");
            }
            String filled = resolveActive(roleCode, deptId, null);
            if (filled == null) {
                throw new IllegalStateException("未配账号，在岗目录里也没有 " + roleCode + "@" + deptId);
            }
            log.info("岗位 {} 未配账号，按角色码 {} 从在岗目录取到 {}（科室 {}）", role, roleCode, filled, deptId);
            return remember(loginAs(filled, password, role, roleCode, deptId), filled, password);
        }
        try {
            return remember(loginAs(user, password, role, roleCode, deptId), user, password);
        } catch (RuntimeException first) {
            String filled = resolveActive(roleCode, deptId, user);
            if (filled == null) {
                throw first;
            }
            RoleSession s = remember(loginAs(filled, password, role, roleCode, deptId), filled, password);
            log.warn("岗位 {}（{}）登录/切岗失败（{}），改用同角色在岗的 {}",
                    role, user, first.getMessage(), filled);
            return s;
        }
    }

    /** 在岗目录：直读 HIS 库优先，库连不上才走接口；都没有返回 null（宁可缺岗位，不拿错人顶）。 */
    private String resolveActive(String roleCode, Long deptId, String exclude) {
        if (hisDb != null && hisDb.available()) {
            String fromDb = hisDb.findUsername(roleCode, deptId, exclude);
            if (fromDb != null && !fromDb.isBlank()) {
                return fromDb;
            }
        }
        return directory == null ? null : directory.findUsername(roleCode, deptId, exclude);
    }

    /**
     * 记下这枚 token 是哪个账号、什么密码、什么时候登的。
     *
     * <p>会诊这类「单据等几个小时才轮到某个科室」的链路，占位 token 早就过期了；
     * 到点动作前要能拿原账号重新登一次，所以账号/密码/登录时刻都跟着 token 存一份。
     */
    private RoleSession remember(RoleSession s, String username, String password) {
        if (s != null && username != null && !username.isBlank()) {
            userByToken.put(s.token(), username);
            if (password != null) {
                pwdOf.put(username, password);
            }
            loginAtByToken.put(s.token(), System.currentTimeMillis());
        }
        return s;
    }

    private static BizSimProperties.Account defaultAdmin(BizSimProperties props) {
        BizSimProperties.Account a = new BizSimProperties.Account();
        a.setRole("admin");
        a.setUsername(props.getUsername());
        a.setPassword(props.getPassword());
        return a;
    }

    private RoleSession loginAs(String username, String password,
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

    /**
     * 按执行科室取「签得动这一科检查报告」的诊断医师。
     *
     * <p>HIS 的检查审核有两道硬拦：① 审核人要过执行科室的数据范围；② 审核人不能是写报告的人。
     * 所以签字人不能全院随便挑一个医技/医师：功能科的单只有功能科的诊断医师签得动，
     * 彩超只有超声医学科签得动。按科室问在岗目录，依次试「检查诊断医师(10063) →
     * 超声诊断医师(10060) → 放射诊断医师(10030)」，都没有就返回 null（由调用方记缺岗位）。
     *
     * <p>补登结果与「补不上」的结论都缓存：一张检查单一轮巡一次，不能每张单都重新登录。
     */
    public synchronized RoleSession inspectionAuditorFor(long deptId) {
        if (deptId <= 0 || props == null || auth == null) {
            return null;
        }
        RoleSession cached = insAuditorByDept.get(deptId);
        if (cached != null) {
            return cached;
        }
        if (insAuditorMissed.contains(deptId)) {
            return null;
        }
        for (String roleCode : INSPECTION_DOCTOR_ROLE_CODES) {
            String user = resolveActive(roleCode, deptId, null);
            if (user == null || user.isBlank()) {
                continue;
            }
            try {
                RoleSession s = loginWithFallback(user, props.getPassword(), "insaudit", roleCode, deptId);
                byRole.computeIfAbsent("insaudit", k -> new ArrayList<>()).add(s);
                insAuditorByDept.put(deptId, s);
                log.info("检查报告签字医师已就绪：{}（科室 {}，角色 {}）", s.realName(), deptId, roleCode);
                return s;
            } catch (Exception e) {
                log.warn("科室 {} 的检查诊断医师 {} 登录/切岗失败：{}", deptId, user, e.getMessage());
            }
        }
        insAuditorMissed.add(deptId);
        log.warn("科室 {} 没有可签检查报告的诊断医师（10063/10060/10030 均无在岗），该科检查单会停在「已出结果」", deptId);
        return null;
    }

    public List<RoleSession> all(String role) {
        return byRole.getOrDefault(role, List.of());
    }

    /**
     * 按角色码找已登录的会话（不差别名）。
     *
     * <p>用途：排台这类「权限只授给某一个具体岗位」的动作按码取人，配置别名写错/没绑上时
     * 也不会静默退化成用申请人的会话去撞 403。
     */
    public synchronized RoleSession byRoleCode(String roleCode) {
        if (roleCode == null || roleCode.isBlank()) {
            return null;
        }
        for (List<RoleSession> list : byRole.values()) {
            for (RoleSession s : list) {
                if (roleCode.equals(s.roleCode())) {
                    return s;
                }
            }
        }
        return null;
    }

    /**
     * 取一个该岗位的会话（多账号时随机挑）；没有该岗位返回 null，由调用方记一次「缺岗位」。
     *
     * <p>早先按 cursor 递增轮转，问题是 cursor 随进程重建归零，每次重启后第一单永远落在
     * 列表第二个账号上（急诊三个医生就会一直挂同一个人名下，看起来像"全科室只有一个医生在干活"）。
     * 真实科室里谁在岗谁接，本来就是随机的，这里改成随机取，重启也不会带偏分布。
     */
    public synchronized RoleSession one(String role) {
        List<RoleSession> list = byRole.get(role);
        if (list == null || list.isEmpty()) {
            return null;
        }
        if (list.size() == 1) {
            return list.get(0);
        }
        return list.get(SimRand.r().nextInt(list.size()));
    }

    /**
     * 取「本科室」的岗位会话：急诊登记这类单据会被 HIS {@code DeptScopeGuard} 按岗位科室收口，
     * 登进来的账号只要不在该科室，登记就直接 403（实测把急诊从动线上摘掉一小时）。
     * 先挑同科室会话，没有才退回 {@link #one(String)} 的随机派发。
     */
    public synchronized RoleSession oneForDept(String role, long deptId) {
        List<RoleSession> list = byRole.get(role);
        if (list == null || list.isEmpty()) {
            return null;
        }
        List<RoleSession> same = new ArrayList<>();
        for (RoleSession s : list) {
            if (s.deptId() == deptId) {
                same.add(s);
            }
        }
        if (same.isEmpty()) {
            return one(role);
        }
        return same.size() == 1 ? same.get(0) : same.get(SimRand.r().nextInt(same.size()));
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

    /**
     * 人员目录的取数口径：看板上要能一眼看出「这些人是从 HIS 库直读的，还是退回接口/yml 快照」。
     *
     * <p>直读不可用（没配 his-db 或库连不上）时 source=his-api/yml——那种情况下离职的人不会自动失效，
     * 只能靠 accounts.yaml 手工维护，正是这个改造要消掉的状态。
     */
    public Map<String, Object> directoryStatus() {
        Map<String, Object> out = new LinkedHashMap<>();
        boolean db = hisDb != null && hisDb.available();
        out.put("source", db ? "his-db" : "his-api/yml");
        out.put("directoryFill", props != null && props.isDirectoryFill());
        if (hisDb != null) {
            out.put("hisDb", hisDb.snapshotSummary());
        }
        out.put("configuredAccounts", props == null ? 0 : props.getAccounts().size());
        Map<String, Integer> roleCount = new LinkedHashMap<>();
        byRole.forEach((role, list) -> roleCount.put(role, list.size()));
        out.put("roles", roleCount);
        return out;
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

    /**
     * 按诊断科室取医师会话；启动岗位池没有该科室医生时，按在岗目录临时补登一位。
     *
     * <p>慢特病申请是低频动作，不为所有住院科室预登医生；但申请科室必须与诊断科室一致，
     * 不能拿随机门诊医生跨科提交。补登失败的非连接类错误缓存，避免每轮重复撞登录。
     */
    public RoleSession doctorForDeptOrLogin(long deptId) {
        RoleSession existing = doctorByDept(deptId);
        if (existing != null) {
            return existing;
        }
        if (deptId <= 0 || props == null || auth == null || doctorMissed.contains(deptId)) {
            return null;
        }
        synchronized (doctorFilledByDept) {
            RoleSession cached = doctorFilledByDept.get(deptId);
            if (cached != null) {
                return cached;
            }
            try {
                String user = resolveActive("10013", deptId, null);
                if (user == null || user.isBlank()) {
                    doctorMissed.add(deptId);
                    log.warn("科室 {} 没有可用医师账号，慢特病医生申请跳过", deptId);
                    return null;
                }
                RoleSession s = loginWithFallback(user, props.getPassword(), "doctor", "10013", deptId);
                byRole.computeIfAbsent("doctor", k -> new ArrayList<>()).add(s);
                doctorFilledByDept.put(deptId, s);
                log.info("慢特病申请医师岗位已就绪：{}（科室 {}）", s.realName(), deptId);
                return s;
            } catch (Exception e) {
                if (e.getMessage() == null || !e.getMessage().contains("ConnectException")) {
                    doctorMissed.add(deptId);
                }
                log.warn("科室 {} 医师登录/切岗失败：{}", deptId, e.getMessage());
                return null;
            }
        }
    }

    /**
     * 按员工工号取医生会话，池里没有就按全院人员目录补登该医生的账号。
     * 用于主管医师本人办理出院/文书等必须是经治医生本人的动作（急诊转 ICU、ICU 转出后诸如此类）。
     */
    public synchronized RoleSession loginDoctorByEmployeeId(long employeeId) {
        RoleSession cached = doctorByEmployeeId(employeeId);
        if (cached != null) {
            return cached;
        }
        if (employeeId <= 0 || userDirectory == null || props == null) {
            log.warn("按工号补登主管医师跳过：empId={} dir={} props={}", employeeId, userDirectory != null, props != null);
            return null;
        }
        UserDirectory.Staff st = userDirectory.staffByEmpId(employeeId);
        if (st == null) {
            log.warn("按工号补登主管医师跳过：empId={} 人员目录无此在职员工（st=null）", employeeId);
            return null;
        }
        String userName = st.userName();
        if (userName == null || userName.isBlank()) {
            // 兜底：账号列表按真实姓名匹配（同名多人时要求工号可对上）
            for (UserDirectory.Account a : userDirectory.accounts()) {
                if (a.status() == 1 && a.userName() != null && !a.userName().isBlank()
                        && a.realName().equals(st.empName())
                        && (a.empId() <= 0 || a.empId() == employeeId)) {
                    userName = a.userName();
                    break;
                }
            }
        }
        if (userName == null || userName.isBlank()) {
            log.warn("按工号补登主管医师跳过：empId={} 无可用登录名（st={}）", employeeId, st);
            return null;
        }
        // 急诊医生（10019）转 ICU 后仍是住院单主治：出院评估/出院办理都认 10019；有执业医生岗优先 10013
        String roleCode = st.hasRole("10013") ? "10013"
                : st.hasRole("10037") ? "10037"
                : st.hasRole("10019") ? "10019" : "10013";
        try {
            RoleSession s = loginWithFallback(userName, props.getPassword(),
                    "doctor", roleCode, st.deptId());
            byRole.computeIfAbsent("doctor", k -> new ArrayList<>()).add(s);
            log.info("按工号补登主管医师：{}（员工 {}，账号 {}，角色 {}，科室 {}）",
                    s.realName(), employeeId, userName, roleCode, st.deptId());
            return s;
        } catch (Exception e) {
            log.warn("按工号补登主管医师 {} 失败（账号 {} 角色 {}）：{}", employeeId, userName, roleCode, e.getMessage());
            return null;
        }
    }

    /**
     * 取指定科室的科主任（10037）会话。
     *
     * <p>死亡证明的审核是科内把关，HIS 按死亡科室做数据范围收口：别的科室科主任点审核会被 403，
     * 所以不能拿 {@link #loginChiefDoctor()} 随便顶一位，必须按科室找人。
     */
    public synchronized RoleSession chiefFor(long deptId) {
        for (RoleSession s : doctors()) {
            if ("10037".equals(s.roleCode()) && s.deptId() == deptId) {
                return s;
            }
        }
        if (userDirectory == null) {
            return null;
        }
        for (UserDirectory.Staff st : userDirectory.staff()) {
            if (st.hasRole("10037") && st.deptId() == deptId) {
                return loginDoctorByEmployeeId(st.empId());
            }
        }
        return null;
    }

    /**
     * 取科主任（10037）会话：用于主管医师为急诊医生（10019，无住院病历权限）时，
     * 按 HIS「科主任可代为主持出院评估」口径完成评估与出院办理。
     */
    public synchronized RoleSession loginChiefDoctor() {
        for (RoleSession s : doctors()) {
            if ("10037".equals(s.roleCode())) {
                return s;
            }
        }
        if (userDirectory == null || props == null) {
            log.warn("补登科主任跳过：目录或配置为空");
            return null;
        }
        int chiefCount = 0;
        for (UserDirectory.Staff st : userDirectory.staff()) {
            if (!st.hasRole("10037")) {
                continue;
            }
            chiefCount++;
            log.info("科主任候选：{}（员工 {}，账号 {}，角色 {}，科室 {}）", st.empName(), st.empId(),
                    st.userName(), st.roleCodes(), st.deptId());
            String userName = st.userName();
            if (userName == null || userName.isBlank()) {
                for (UserDirectory.Account a : userDirectory.accounts()) {
                    if (a.status() == 1 && a.userName() != null && !a.userName().isBlank()
                            && a.realName().equals(st.empName())) {
                        userName = a.userName();
                        break;
                    }
                }
            }
            if (userName == null || userName.isBlank()) {
                continue;
            }
            try {
                RoleSession s = loginWithFallback(userName, props.getPassword(),
                        "doctor", "10037", st.deptId());
                byRole.computeIfAbsent("doctor", k -> new ArrayList<>()).add(s);
                log.info("补登科主任会话：{}（员工 {}，账号 {}，科室 {}）",
                        s.realName(), st.empId(), userName, st.deptId());
                return s;
            } catch (Exception e) {
                log.warn("补登科主任 {} 失败：{}", userName, e.getMessage());
            }
        }
        log.warn("补登科主任结束：候选 {} 人，均无可用账号", chiefCount);
        return null;
    }

    /**
     * 按员工工号找急诊医生（10019）会话。
     *
     * <p>急诊不按科室排班矩阵登录，走账号清单里的 erdoctor；多医生轮转后，同一个患者的
     * 接诊/转归必须回到登记时派给他的那位医生——HIS 认号主，别人点接诊会被判「已由他人接诊」。
     */
    public RoleSession erDoctorByEmployeeId(long employeeId) {
        if (employeeId <= 0) {
            return null;
        }
        for (List<RoleSession> list : byRole.values()) {
            for (RoleSession s : list) {
                if ("10019".equals(s.roleCode()) && s.employeeId() == employeeId) {
                    return s;
                }
            }
        }
        return null;
    }

    /**
     * 按急诊号主员工 ID 临时登录本人会话。
     *
     * <p>HIS 接诊接口认 {@code biz_emergency.doctor_id}：候诊单派给 A 后，B 即使是同科室急诊医生
     * 也会被「已由 A 接诊，请勿重复接诊」拦下。启动账号清单只覆盖少量轮转医生，历史/排班自动派单
     * 产生的号主必须按人员目录补登，不能退化成随机医生硬抢。
     *
     * <p>这里刻意不走 {@link #loginWithFallback}：它在原账号失败时会换成同岗位另一个人，
     * 对「必须号主本人接诊」的场景仍然是错的人。登录失败只返回 null，由调用方按单据冷却跳过。
     */
    public synchronized RoleSession loginErDoctorByEmployeeId(long employeeId, long deptId) {
        RoleSession cached = erDoctorByEmployeeId(employeeId);
        if (cached != null) {
            return cached;
        }
        long now = System.currentTimeMillis();
        Long retryAt = erOwnerLoginRetryAt.get(employeeId);
        if (retryAt != null && retryAt > now) {
            return null;
        }
        if (employeeId <= 0 || userDirectory == null || props == null || auth == null) {
            erOwnerLoginRetryAt.put(employeeId, now + 10 * 60_000L);
            return null;
        }

        UserDirectory.Staff st = userDirectory.staffByEmpId(employeeId);
        if (st == null || !st.hasRole("10019")) {
            log.warn("急诊号主补登跳过：empId={} 不在岗或无急诊医生角色 10019", employeeId);
            erOwnerLoginRetryAt.put(employeeId, now + 30 * 60_000L);
            return null;
        }

        String userName = st.userName();
        if (userName == null || userName.isBlank()) {
            for (UserDirectory.Account a : userDirectory.accounts()) {
                if (a.status() == 1 && a.userName() != null && !a.userName().isBlank()
                        && a.realName().equals(st.empName())
                        && (a.empId() <= 0 || a.empId() == employeeId)) {
                    userName = a.userName();
                    break;
                }
            }
        }
        if (userName == null || userName.isBlank()) {
            log.warn("急诊号主补登跳过：empId={} name={} 无可用登录账号", employeeId, st.empName());
            erOwnerLoginRetryAt.put(employeeId, now + 30 * 60_000L);
            return null;
        }

        long targetDept = deptId > 0 ? deptId : st.deptId();
        try {
            RoleSession s = remember(loginAs(userName, props.getPassword(), "erdoctor", "10019",
                    targetDept > 0 ? targetDept : null), userName, props.getPassword());
            byRole.computeIfAbsent("erdoctor", k -> new ArrayList<>()).add(s);
            erOwnerLoginRetryAt.remove(employeeId);
            log.info("急诊号主会话已补登：{}（员工 {}，账号 {}，科室 {}）",
                    s.realName(), employeeId, userName, s.deptId());
            return s;
        } catch (Exception e) {
            erOwnerLoginRetryAt.put(employeeId, now + 10 * 60_000L);
            log.warn("急诊号主补登失败：empId={} user={} dept={}：{}",
                    employeeId, userName, targetDept, e.getMessage());
            return null;
        }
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

    /**
     * 按今天的护理排班把「当班分诊护士」换成会话。
     *
     * <p>原来每个科室的分诊护士是配置里写死的一个账号，签到/分诊永远记在那个人头上——
     * 看板上一个护士一天分诊几百个患者，别的人一个都没有。真实门诊是谁排班谁分诊。
     * 当班护士没有系统账号、或者登录/切岗失败时，保留原配置的人，不让链路断在「缺岗位」上。
     *
     * @param duties 科室 → 当班护士（来自 {@link TriageRoster}）
     */
    public synchronized void attachOnDutyTriage(Map<Long, TriageRoster.Duty> duties) {
        if (duties == null || duties.isEmpty()) {
            return;
        }
        int switched = 0;
        int keep = 0;
        for (Map.Entry<Long, TriageRoster.Duty> e : duties.entrySet()) {
            long deptId = e.getKey();
            TriageRoster.Duty duty = e.getValue();
            if (duty == null || duty.employeeId() <= 0) {
                continue;
            }
            RoleSession hit = null;
            for (RoleSession r : all("triage")) {
                if (r.employeeId() == duty.employeeId()) {
                    hit = r;
                    break;
                }
            }
            if (hit == null) {
                String user = usernameOfEmployee(duty.employeeId());
                if (user == null || user.isBlank()) {
                    keep++;
                    continue;
                }
                try {
                    hit = loginWithFallback(user, props.getPassword(), "triage", "10020", deptId);
                    byRole.computeIfAbsent("triage", k -> new ArrayList<>()).add(hit);
                } catch (Exception ex) {
                    keep++;
                    log.debug("科室 {} 的当班分诊护士 {} 登录失败：{}", deptId, user, ex.getMessage());
                    continue;
                }
            }
            triageByDept.put(deptId, hit);
            switched++;
        }
        log.info("门诊分诊按当班表就位：{} 个科室改用今日在岗护士，{} 个科室查不到账号/登不上（沿用配置）",
                switched, keep);
    }

    /** 工号 → 登录账号：UserDirectory 的账号快照里带工号，护理排班只给工号。 */
    private String usernameOfEmployee(long empId) {
        if (userDirectory == null || empId <= 0) {
            return null;
        }
        for (UserDirectory.Account a : userDirectory.accounts()) {
            if (a.empId() == empId) {
                return a.userName();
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
                    s = loginWithFallback(user, props.getPassword(), "headnurse", "10021", deptId);
                } else {
                    // 配置里没这个科室：按「在岗护士长 → 在岗护士」问目录（库直读优先，接口兜底），
                    // 都不配才对调用方说这块没人——不拿别科护士顶。
                    user = resolveActive("10021", deptId, null);
                    if (user != null && !user.isBlank()) {
                        s = loginWithFallback(user, props.getPassword(), "headnurse", "10021", deptId);
                    } else {
                        user = resolveActive("10014", deptId, null);
                        if (user != null && !user.isBlank()) {
                            s = loginWithFallback(user, props.getPassword(), "nurse", "10014", deptId);
                        }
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
                // HIS 暂时不可达（ConnectException）不能记成「本科室没账号」，否则 HIS 恢复后也永远补不上
                if (e.getMessage() == null || !e.getMessage().contains("ConnectException")) {
                    wardNurseMissed.add(deptId);
                }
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
                // 配置里没有本科室护士长：问在岗目录（库直读优先），HIS 里也没有才认「本科室没这个岗」
                user = resolveActive("10021", deptId, null);
            }
            if (user == null || user.isBlank()) {
                return null;
            }
            try {
                RoleSession s = loginWithFallback(user, props.getPassword(), "headnurse", "10021", deptId);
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

    /**
     * 按科室补登一位医师（10013），池里已有就直接给。
     *
     * <p>会诊可以发到任何科室，而出诊矩阵只覆盖门诊排班的那几个科室：扫描到某个科室有待办、
     * 池里却没有该科室医师时走这里——先按矩阵里该科室的排班医生登，矩阵没有就问 HIS 员工目录
     * 要一个在职医师。补不上返回 null，由调用方记「缺岗位」，不拿别科医生或管理员顶。
     */
    public synchronized RoleSession loginDoctorForDept(long deptId) {
        if (deptId <= 0) {
            return null;
        }
        RoleSession cached = doctorByDept(deptId);
        if (cached != null) {
            return cached;
        }
        String user = null;
        if (props != null) {
            for (BizSimProperties.Journey.Dept dept : props.getJourney().getDepts()) {
                if (dept.getId() != deptId) {
                    continue;
                }
                for (BizSimProperties.Journey.Clinic clinic : dept.getClinics()) {
                    if (clinic.getUsername() != null && !clinic.getUsername().isBlank()) {
                        user = clinic.getUsername();
                        break;
                    }
                }
                break;
            }
        }
        try {
            RoleSession s = loginWithFallback(user, props == null ? null : props.getPassword(),
                    "doctor", "10013", deptId);
            byRole.computeIfAbsent("doctor", k -> new ArrayList<>()).add(s);
            log.info("受邀科室补登医师会话：{}（科室 {}）", s.realName(), deptId);
            return s;
        } catch (Exception e) {
            // 该科室 HIS 里没有在岗医师：每轮都会撞一次，同一科室只提示一句
            if (noDoctorSaid.add(deptId)) {
                log.info("科室 {} 没有可用的医师账号，该科室的会诊跳过（同一科室只提示一次）：{}",
                        deptId, e.getMessage());
            } else {
                log.debug("科室 {} 仍无医师账号：{}", deptId, e.getMessage());
            }
            return null;
        }
    }

    /**
     * 要拿这个会话干活了：过期就用本人账号重登一次，没过期原样返回。
     *
     * <p>会诊单可能躺几个小时才轮到某个科室，占位 token 早过了有效期；这里按「到点就用这个账号
     * 登上去直接操作」处理——先重登，再拿新 token 去接诊/出结论，而不是撞一个 401 记冷却。
     *
     * @param refreshMinutes 允许的最大空闲分钟数；≤0 表示强制重登（401 重试用）
     * @return 可用的会话；重登失败时退回旧会话，让调用方按正常失败路径记账
     */
    public synchronized RoleSession reloginOrSelf(RoleSession s, int refreshMinutes) {
        if (s == null) {
            return null;
        }
        if (refreshMinutes > 0) {
            Long at = loginAtByToken.get(s.token());
            if (at != null && System.currentTimeMillis() - at < refreshMinutes * 60_000L) {
                return s;
            }
        }
        try {
            return relogin(s);
        } catch (Exception e) {
            log.warn("岗位 {}({}) 会话重登失败，仍用旧 token：{}", s.role(), s.deptId(), e.getMessage());
            return s;
        }
    }

    /**
     * 用原账号重登一次，把池里的旧会话原地换掉。
     *
     * <p>不是新开一个会话挂进池子：按科室索引的那几张表（分诊、排班、病区护理）都拿着旧引用，
     * 只有原地替换，后续按科室取到的才是新 token。
     */
    public synchronized RoleSession relogin(RoleSession old) {
        if (old == null) {
            throw new IllegalStateException("没有可重登的会话");
        }
        String user = userByToken.get(old.token());
        if (user == null || user.isBlank()) {
            throw new IllegalStateException("会话没记账号名，无法重登");
        }
        String pwd = pwdOf.getOrDefault(user, props == null ? null : props.getPassword());
        RoleSession fresh = loginWithFallback(user, pwd, old.role(), old.roleCode(), old.deptId());
        for (List<RoleSession> list : byRole.values()) {
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i) == old) {
                    list.set(i, fresh);
                }
            }
        }
        triageByDept.replaceAll((k, v) -> v == old ? fresh : v);
        schedulerByDept.replaceAll((k, v) -> v == old ? fresh : v);
        wardNurseByDept.replaceAll((k, v) -> v == old ? fresh : v);
        userByToken.remove(old.token());
        loginAtByToken.remove(old.token());
        log.info("岗位会话已重登：{}（{}@{}, {}）", fresh.realName(), fresh.role(), fresh.deptId(), fresh.roleCode());
        return fresh;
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
