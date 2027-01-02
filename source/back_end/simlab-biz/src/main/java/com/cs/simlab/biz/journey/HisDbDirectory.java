package com.cs.simlab.biz.journey;

import com.cs.simlab.biz.config.BizSimProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 人员目录：直连 HIS 库读「当前在岗的人、他的登录账号、岗位科室」。
 *
 * <p>为什么不走 HIS 接口：{@code /system/employee/listPage} 是按科室/角色分页过滤的，
 * 一页最多 200 条、离职与停岗的口径又由接口自己拼；仿真要的是「全院此刻谁在岗」这一张表，
 * 接口漏一个人，仿真就会少一个岗位、或者拿着离职的人反复登。这里一条 SQL 直接从
 * {@code sys_employee × sys_employee_post × sys_role × sys_user} 取，口径写死在 SQL 里，
 * 不随哪个接口改版而变。
 *
 * <p>在岗口径（与 HIS 自身鉴权一致）：员工未删、启用、任职状态=在职；岗位未删、角色启用、
 * 生效日 ≤ 今天 ≤ 失效日；账号未删、状态=启用。岗位过期的人算「不在岗」——他能登录，
 * 但切不到那个岗位，仿真拿他做业务只会撞 403。
 *
 * <p>配置或 HIS 库连不上就 {@link #available()} 返回 false，调用方退回接口目录 / yml 快照，
 * 不让「库挂了」变成「仿真起不来」。
 *
 * <p>全进程共用一个实例（{@link #from} 按 url+账号做单例）：人员快照与各维度查询结果只有一份缓存，
 * 各服务自己 {@code new} 一份等于同一张人员表被反复查、各自各的断连冷却。
 */
public final class HisDbDirectory {

    private static final Logger log = LoggerFactory.getLogger(HisDbDirectory.class);

    /** 人事数据在一天里变化有限：10 分钟内复用上一次查询，别每单都连一次库。 */
    private static final long TTL_MS = 10 * 60 * 1000L;

    /** 一次查询的行数上限：全院在职员工 × 岗位约 700 行，留足余量即可。 */
    private static final int MAX_ROWS = 5000;

    /** 一行：某位在岗员工在某科室的某个岗位（含登录账号）。 */
    public record Person(String userName, String realName, long empId, String empName, String empCode,
                         int empType, int gender, long deptId, String deptName,
                         String roleCode, boolean primary, String lastLoginTime) {
        public boolean hasAccount() {
            return userName != null && !userName.isBlank();
        }

        /** 从未登录过：HIS 里 last_login_time 为空就是没登过。 */
        public boolean neverLogged() {
            return lastLoginTime == null || lastLoginTime.isBlank();
        }
    }

    /** 慢特病申请候选患者：真实住院诊断命中病种 ICD、且没有在途申请或有效待遇。 */
    public record ChronicCandidate(long patientId, String patientNo, String patientName,
                                   String medicalInsuranceNo, String icdCode, String icdName,
                                   long deptId, String deptName, String doctorName,
                                   LocalDate diagnoseDate) {
    }

    /** 带时间戳的查询结果：过期即重查，不做主动失效。 */
    private record Cached<T>(T value, long at) {
        boolean fresh() {
            return System.currentTimeMillis() - at < TTL_MS;
        }
    }

    private final String url;
    private final String username;
    private final String password;

    /** 连不上时暂停直读的截止时刻：HIS 库缓过来就自动恢复，不用重启仿真。 */
    private volatile long brokenUntil;

    private final Map<String, Cached<List<Person>>> byRole = new ConcurrentHashMap<>();
    private volatile Cached<List<Person>> snapshot;
    private volatile Cached<Set<String>> activeAccounts;

    /**
     * 全进程共用一个实例：HTTP 缓存、断连冷却、人员快照都只维护一份。
     *
     * <p>一台 HIS 库对应一个目录——各服务各自 {@code new} 一份，等于同一张人员表被反复查
     * （每次启动几十条 SQL），也各自各的冷却状态。
     */
    private static final Map<String, HisDbDirectory> SHARED = new ConcurrentHashMap<>();

    private HisDbDirectory(String url, String username, String password) {
        this.url = url;
        this.username = username;
        this.password = password;
    }

    /** 从配置建目录；没配 url 返回 null（调用方按「没有直读能力」处理）。 */
    public static HisDbDirectory from(BizSimProperties props) {
        if (props == null || props.getHisDb() == null) {
            return null;
        }
        BizSimProperties.HisDb cfg = props.getHisDb();
        if (cfg.getUrl() == null || cfg.getUrl().isBlank()) {
            return null;
        }
        String key = cfg.getUrl() + "#" + cfg.getUsername();
        return SHARED.computeIfAbsent(key, k -> new HisDbDirectory(cfg.getUrl(), cfg.getUsername(), cfg.getPassword()));
    }

    /** 直读能力：已配置且最近没失败过。 */
    public boolean available() {
        return url != null && !url.isBlank() && System.currentTimeMillis() >= brokenUntil;
    }

    // ───────────────────────── 对外查询 ─────────────────────────

    /**
     * 某角色（可限定科室）当前在岗的人，账号齐全的排前面。
     *
     * @param deptId 为 null/≤0 时不限科室
     */
    public List<Person> peopleOfRole(String roleCode, Long deptId) {
        if (!available() || roleCode == null || roleCode.isBlank()) {
            return List.of();
        }
        String key = roleCode + "@" + (deptId == null || deptId <= 0 ? "-" : deptId);
        Cached<List<Person>> cached = byRole.get(key);
        if (cached != null && cached.fresh()) {
            return cached.value();
        }
        try {
            List<Person> rows = query(List.of(roleCode), null, deptId == null || deptId <= 0 ? null : deptId);
            byRole.put(key, new Cached<>(rows, System.currentTimeMillis()));
            return rows;
        } catch (RuntimeException e) {
            broken();
            log.warn("直连 HIS 库取 {} 在岗人员失败，{} 分钟内不再直读：{}", roleCode, TTL_MS / 60000, e.getMessage());
            return List.of();
        }
    }

    /**
     * 若干角色之一（+ 科室）当前在岗的人：一条 SQL 取全，调用侧再按角色细分。
     *
     * <p>用于「按岗位码集合找候选」（总值班点位、科室医师池）这类场景：
     * 原来按角色逐个调 {@code listPage} 是 N 次分页请求 + 每页 200 行上限，人多了会漏。
     */
    public List<Person> peopleOfRoles(Collection<String> roleCodes, Long deptId) {
        List<String> codes = roleCodes == null ? List.of()
                : roleCodes.stream().filter(c -> c != null && !c.isBlank()).distinct().toList();
        if (!available() || codes.isEmpty()) {
            return List.of();
        }
        String key = "roles:" + String.join(",", codes) + "@" + (deptId == null || deptId <= 0 ? "-" : deptId);
        Cached<List<Person>> cached = byRole.get(key);
        if (cached != null && cached.fresh()) {
            return cached.value();
        }
        try {
            List<Person> rows = query(codes, null, deptId == null || deptId <= 0 ? null : deptId);
            byRole.put(key, new Cached<>(rows, System.currentTimeMillis()));
            return rows;
        } catch (RuntimeException e) {
            broken();
            log.warn("直连 HIS 库取 {} 在岗人员失败，{} 分钟内不再直读：{}", codes, TTL_MS / 60000, e.getMessage());
            return List.of();
        }
    }

    /**
     * 某岗位类别（{@code sys_role.staff_type}：1医生 2护理 3医技 4药学 5收费 6行政其他）的在岗人。
     *
     * <p>按类别拉人是一条 SQL；接口那条是按科室分页 + 每页 200 上限，科室人多就漏。
     */
    public List<Person> peopleOfStaffType(Integer staffType, Long deptId) {
        if (!available() || staffType == null) {
            return List.of();
        }
        String key = "staffType:" + staffType + "@" + (deptId == null || deptId <= 0 ? "-" : deptId);
        Cached<List<Person>> cached = byRole.get(key);
        if (cached != null && cached.fresh()) {
            return cached.value();
        }
        try {
            List<Person> rows = query(null, staffType, deptId == null || deptId <= 0 ? null : deptId);
            byRole.put(key, new Cached<>(rows, System.currentTimeMillis()));
            return rows;
        } catch (RuntimeException e) {
            broken();
            log.warn("直连 HIS 库取岗位类别 {} 在岗人员失败，{} 分钟内不再直读：{}", staffType, TTL_MS / 60000, e.getMessage());
            return List.of();
        }
    }

    /**
     * 按角色（+ 科室）取一个当前在岗人员的登录账号。
     *
     * @param exclude 已经在用的账号，跳过，避免同一个账号被顶到两个岗位
     * @return 查不到返回 null
     */
    public String findUsername(String roleCode, Long deptId, String exclude) {
        for (Person p : peopleOfRole(roleCode, deptId)) {
            if (!p.hasAccount()) {
                continue;
            }
            if (exclude != null && !exclude.isBlank() && exclude.equals(p.userName())) {
                continue;
            }
            return p.userName();
        }
        return null;
    }

    /** 这个登录账号此刻是否还具备「在岗且岗位有效期覆盖今天」的资格。 */
    public boolean isActiveAccount(String userName) {
        if (!available() || userName == null || userName.isBlank()) {
            return false;
        }
        Set<String> names = activeAccountNames();
        return names.contains(userName);
    }

    /** 该账号此刻是否在指定科室持指定角色在岗（校验 yml 配置快照没指到错岗/离职的人）。 */
    public boolean accountInDeptRole(String userName, String roleCode, Long deptId) {
        if (!available() || userName == null || userName.isBlank()) {
            return false;
        }
        for (Person p : peopleOfRole(roleCode, deptId)) {
            if (userName.equals(p.userName())) {
                return true;
            }
        }
        return false;
    }

    /** 全院在岗人员 + 岗位 + 账号（一次查询，给人员目录/补登用）。 */
    public List<Person> snapshot() {
        if (!available()) {
            return List.of();
        }
        Cached<List<Person>> cached = snapshot;
        if (cached != null && cached.fresh()) {
            return cached.value();
        }
        try {
            List<Person> rows = query(null, null, null);
            snapshot = new Cached<>(rows, System.currentTimeMillis());
            return rows;
        } catch (RuntimeException e) {
            broken();
            log.warn("直连 HIS 库取全院人员失败，{} 分钟内不再直读：{}", TTL_MS / 60000, e.getMessage());
            return List.of();
        }
    }

    private Set<String> activeAccountNames() {
        Cached<Set<String>> cached = activeAccounts;
        if (cached != null && cached.fresh()) {
            return cached.value();
        }
        Set<String> out = new LinkedHashSet<>();
        for (Person p : snapshot()) {
            if (p.hasAccount()) {
                out.add(p.userName());
            }
        }
        activeAccounts = new Cached<>(out, System.currentTimeMillis());
        return out;
    }

    // ───────────────────────── SQL ─────────────────────────

    /**
     * 患者最近一份已提交/已归档的门诊病历 id。
     *
     * <p>复诊挂号要带 revisitRecordId（HIS 按原就诊记录算收费策略与间隔天数），
     * 这个 id 属于「基础资料回读」，走只读直连；写仍然只能调 HIS 接口。
     *
     * @return 没有历史病历返回 0
     */
    public long latestOutpatientRecordId(long patientId) {
        if (!available() || patientId <= 0) {
            return 0L;
        }
        String sql = """
                SELECT id FROM biz_medical_record
                WHERE patient_id = ? AND del_flag = 0 AND record_status IN (2, 3)
                ORDER BY visit_date DESC, create_time DESC
                LIMIT 1
                """;
        try (Connection conn = connect();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, patientId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong("id") : 0L;
            }
        } catch (SQLException e) {
            log.warn("直读 HIS 取患者 {} 最近病历失败：{}", patientId, e.getMessage());
            return 0L;
        }
    }

    /** 一位员工近段区间内的一条已发布班：日期、是否夜班、末班结束时刻、工时分钟。 */
    public record Slot(LocalDate date, boolean night, LocalDateTime endAt, int minutes) {
    }

    /**
     * 只读拉取指定员工在 [from, to] 区间内已生效的排班（跨单元全量），供仿真选员避让岗后休息与连夜。
     * 排班仿真只能写接口；这里回读历史事实用于避让，不改库。
     */
    public Map<Long, List<Slot>> recentSlots(Collection<Long> empIds, LocalDate from, LocalDate to) {
        Map<Long, List<Slot>> out = new LinkedHashMap<>();
        if (!available() || empIds == null || empIds.isEmpty() || from == null || to == null) {
            return out;
        }
        List<Long> ids = new ArrayList<>(empIds);
        String in = ids.stream().map(i -> "?").collect(java.util.stream.Collectors.joining(","));
        String sql = """
                SELECT s.employee_id, s.schedule_date, sc.is_night, sc.start_time, sc.end_time,
                       COALESCE(sc.duration_minutes, 0) minutes
                FROM biz_schedule s JOIN biz_shift sc ON sc.id = s.shift_id
                WHERE s.del_flag = 0 AND s.duty_status = 1 AND s.publish_status IN (2, 4) AND s.shift_id != '0'
                  AND s.schedule_date BETWEEN ? AND ? AND s.employee_id IN (""" + in + ")";
        try (Connection conn = connect();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, from.toString());
            ps.setObject(2, to.toString());
            for (int i = 0; i < ids.size(); i++) {
                ps.setLong(i + 3, ids.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long emp = rs.getLong("employee_id");
                    LocalDate date = LocalDate.parse(rs.getString("schedule_date").substring(0, 10));
                    boolean night = rs.getInt("is_night") == 1;
                    LocalTime start = parseT(rs.getString("start_time"));
                    LocalTime end = parseT(rs.getString("end_time"));
                    LocalDateTime endAt = LocalDateTime.of(date, end);
                    if (!end.isAfter(start)) {
                        endAt = endAt.plusDays(1);
                    }
                    out.computeIfAbsent(emp, k -> new ArrayList<>())
                            .add(new Slot(date, night, endAt, rs.getInt("minutes")));
                }
            }
        } catch (SQLException e) {
            log.warn("直读 HIS 取员工近段排班失败：{}", e.getMessage());
            return out;
        }
        return out;
    }

    private static LocalTime parseT(String t) {
        try {
            return LocalTime.parse(t);
        } catch (Exception e) {
            return LocalTime.of(8, 0);
        }
    }

    /**
     * 一条「应到」的班：谁、什么班、几点该到/该走、以及这条出勤记录现在有没有签到/签退。
     *
     * <p>专门给打卡仿真用：HIS 不内置自动造数，打卡这一环由仿真用员工本人账号点自助打卡，
     * 但「今天谁该上班、全班次窗口」必须先看清——那是排班事实，只读直连取，写仍走 HIS 接口。
     */
    public record AttendPlan(long empId, String empName, String userName, int orgType, long orgId,
                             String orgName, long shiftId, int staffType, LocalDate date,
                             LocalDateTime startAt, LocalDateTime endAt,
                             LocalDateTime checkIn, LocalDateTime checkOut) {
        public boolean hasAccount() {
            return userName != null && !userName.isBlank();
        }
    }

    /**
     * 今天已发布（2-已发布/4-已变更）的「上班」班次，附带该班次已有的签到/签退时刻。
     *
     * <p>夜班跨零点的那条按排班日期归属：昨天 20:00–今天 08:00 的班，今天仍要能签退，
     * 所以会把 {@code cross_day=1} 的昨日班一起带出来。
     */
    public List<AttendPlan> attendancePlans(LocalDate date) {
        List<AttendPlan> out = new ArrayList<>();
        if (!available() || date == null) {
            return out;
        }
        String sql = """
                SELECT s.employee_id, s.employee_name, s.org_type, s.org_id, s.org_name,
                       s.shift_id, s.staff_type, s.schedule_date, s.start_time, s.end_time,
                       u.user_name, a.check_in, a.check_out
                FROM biz_schedule s
                LEFT JOIN biz_shift sc ON sc.id = s.shift_id
                LEFT JOIN sys_user u ON u.emp_id = s.employee_id AND u.del_flag = 0 AND u.status = 1
                LEFT JOIN biz_staff_attendance a ON a.del_flag = 0 AND a.employee_id = s.employee_id
                     AND a.schedule_date = s.schedule_date AND a.org_type = s.org_type
                     AND a.org_id = s.org_id AND a.shift_id = s.shift_id
                WHERE s.del_flag = 0 AND s.duty_status = 1 AND s.publish_status IN (2, 4)
                  AND s.start_time IS NOT NULL AND s.start_time <> ''
                  AND s.end_time IS NOT NULL AND s.end_time <> ''
                  AND (s.schedule_date = ? OR (s.schedule_date = ? AND COALESCE(sc.cross_day, 0) = 1))
                ORDER BY s.start_time, s.employee_id
                """;
        try (Connection conn = connect();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, date.toString());
            ps.setString(2, date.minusDays(1).toString());
            ps.setMaxRows(MAX_ROWS * 2);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    LocalDate day = LocalDate.parse(rs.getString("schedule_date").substring(0, 10));
                    LocalTime start = parseT(rs.getString("start_time"));
                    LocalTime end = parseT(rs.getString("end_time"));
                    LocalDateTime startAt = LocalDateTime.of(day, start);
                    LocalDateTime endAt = LocalDateTime.of(day, end);
                    if (!end.isAfter(start)) {
                        endAt = endAt.plusDays(1);
                    }
                    out.add(new AttendPlan(
                            rs.getLong("employee_id"),
                            rs.getString("employee_name"),
                            rs.getString("user_name"),
                            rs.getInt("org_type"),
                            rs.getLong("org_id"),
                            rs.getString("org_name"),
                            rs.getLong("shift_id"),
                            rs.getInt("staff_type"),
                            day, startAt, endAt,
                            toDateTime(rs.getTimestamp("check_in")),
                            toDateTime(rs.getTimestamp("check_out"))));
                }
            }
        } catch (SQLException e) {
            log.warn("直读 HIS 取当天应到班次失败：{}", e.getMessage());
        }
        return out;
    }

    private static LocalDateTime toDateTime(java.sql.Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime();
    }

    /**
     * 某科室某天的医师排班行（只读）：给门诊开班判断「谁被病区坐班整天占着」。
     *
     * <p>为什么要看这一层：门诊排班与病区坐班是同一张排班表，一个医生一天只有一条班。
     * 病区坐班（clinic_flag=0，08:00-18:00）先把人整天占住，门诊再排就被判「时段重叠」，
     * 结果是每科只剩零星一个医生出诊、甚至整科零出诊——排班页看着「医生都在上班」，
     * 挂号看板却一个可约的号都没有。
     */
    public record DoctorShift(long id, long empId, String empName, String startTime, String endTime,
                              int clinicFlag, int publishStatus, int dutyStatus) {
    }

    public List<DoctorShift> doctorShifts(LocalDate date, long deptId) {
        List<DoctorShift> out = new ArrayList<>();
        if (!available() || date == null || deptId <= 0) {
            return out;
        }
        String sql = """
                SELECT id, employee_id, employee_name, start_time, end_time,
                       clinic_flag, publish_status, duty_status
                FROM biz_schedule
                WHERE del_flag = 0 AND schedule_date = ? AND dept_id = ? AND staff_type = 1
                ORDER BY employee_id, start_time
                """;
        try (Connection conn = connect();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, date.toString());
            ps.setLong(2, deptId);
            ps.setMaxRows(MAX_ROWS);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new DoctorShift(rs.getLong("id"), rs.getLong("employee_id"),
                            rs.getString("employee_name"), rs.getString("start_time"),
                            rs.getString("end_time"), rs.getInt("clinic_flag"),
                            rs.getInt("publish_status"), rs.getInt("duty_status")));
                }
            }
        } catch (SQLException e) {
            log.warn("直读 HIS 取科室当天医师排班失败：{}", e.getMessage());
        }
        return out;
    }

    /** 某天某科室已开出的门诊出诊医生数（clinic_flag=1、已发布）。 */
    public record ClinicDayStat(LocalDate date, long deptId, int clinicDoctors) {
    }

    /** 急诊序列科室（sys_department.dept_type 含 6）：急诊内科/急诊外科/急诊儿科等。缓存一次。 */
    private volatile Set<Long> erDeptIds;

    /**
     * 急诊序列科室集合：这些科室的白班是值守，不能为了门诊出诊让位。
     *
     * <p>读 {@code sys_department.dept_type} 里的 6（急诊），不写死科室 id——
     * 新增急诊科室时这里自动跟着走。库不可用时返回空集（宁可不让位，也不误撤急诊班）。
     */
    public Set<Long> erDeptIds() {
        Set<Long> cached = erDeptIds;
        if (cached != null) {
            return cached;
        }
        Set<Long> out = new HashSet<>();
        if (!available()) {
            return Set.of();
        }
        String sql = """
                SELECT id FROM sys_department
                WHERE del_flag = 0 AND status = 1 AND FIND_IN_SET('6', dept_type)
                """;
        try (Connection conn = connect();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(rs.getLong("id"));
            }
        } catch (SQLException e) {
            log.warn("直读 HIS 取急诊科室失败：{}", e.getMessage());
            return Set.of();
        }
        erDeptIds = out;
        return out;
    }
    public List<ClinicDayStat> clinicDayStats(LocalDate from, LocalDate to) {
        List<ClinicDayStat> out = new ArrayList<>();
        if (!available() || from == null || to == null) {
            return out;
        }
        String sql = """
                SELECT schedule_date, dept_id, COUNT(DISTINCT employee_id) docs
                FROM biz_schedule
                WHERE del_flag = 0 AND staff_type = 1 AND clinic_flag = 1
                  AND duty_status = 1 AND publish_status IN (2, 4)
                  AND schedule_date BETWEEN ? AND ?
                GROUP BY schedule_date, dept_id
                """;
        try (Connection conn = connect();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, from.toString());
            ps.setString(2, to.toString());
            ps.setMaxRows(MAX_ROWS);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new ClinicDayStat(
                            LocalDate.parse(rs.getString("schedule_date").substring(0, 10)),
                            rs.getLong("dept_id"), rs.getInt("docs")));
                }
            }
        } catch (SQLException e) {
            log.warn("直读 HIS 统计门诊出诊医生失败：{}", e.getMessage());
        }
        return out;
    }

    /**
     * 慢特病申请候选患者：按病种目录 ICD（支持 I10-I15 这种区间）去真实住院诊断里找，
     * 排除已有待审核申请或有效待遇的人。
     *
     * <p>直读只用于「找谁符合条件」：医生申请、医保审核仍走 HIS 的申请审批接口。
     */
    public List<ChronicCandidate> chronicCandidates(String icdCode, String diseaseCode, int limit) {
        if (!available() || icdCode == null || icdCode.isBlank()
                || diseaseCode == null || diseaseCode.isBlank()) {
            return List.of();
        }
        String codeRaw = icdCode.trim().toUpperCase();
        String predicate;
        List<String> args = new ArrayList<>();
        if (codeRaw.contains("-")) {
            String[] parts = codeRaw.split("-", 2);
            String start = parts[0].trim();
            String end = parts[1].trim();
            if (start.length() < 2 || end.length() < 2) {
                return List.of();
            }
            char letter = end.charAt(0);
            String num = end.substring(1);
            String upper;
            try {
                upper = letter + String.format("%0" + num.length() + "d", Long.parseLong(num) + 1);
            } catch (NumberFormatException e) {
                return List.of();
            }
            predicate = "d.icd_code >= ? AND d.icd_code < ?";
            args.add(start);
            args.add(upper);
        } else {
            predicate = "d.icd_code LIKE ?";
            args.add(codeRaw + "%");
        }
        args.add(diseaseCode);
        int safeLimit = Math.max(1, Math.min(limit, 200));
        String sql = """
                SELECT p.id AS patient_id, p.patient_no, p.patient_name, p.medical_insurance_no,
                       MAX(d.icd_code) AS icd_code, MAX(d.icd_name) AS icd_name,
                       a.dept_id, MAX(dep.dept_name) AS dept_name,
                       MAX(e.emp_name) AS doctor_name,
                       MAX(DATE(d.create_time)) AS diagnose_date,
                       MAX(COALESCE(a.discharge_time, a.admit_time)) AS last_visit_time
                FROM biz_inpatient_diagnosis d
                JOIN biz_admission a ON a.admission_id = d.admission_id
                JOIN biz_patient p ON p.id = a.patient_id AND p.del_flag = 0
                LEFT JOIN sys_department dep ON dep.id = a.dept_id AND dep.del_flag = 0
                LEFT JOIN sys_employee e ON e.id = a.admit_doctor_id AND e.del_flag = 0
                WHERE d.del_flag = 0
                  AND a.dept_id IS NOT NULL
                  AND %s
                  AND NOT EXISTS (
                    SELECT 1 FROM biz_yb_chronic_reg r
                    WHERE r.del_flag = 0 AND r.patient_id = p.id AND r.disease_code = ?
                      AND (
                        r.reg_status = 0
                        OR (r.reg_status = 1 AND (r.valid_end IS NULL OR r.valid_end >= CURDATE()))
                      )
                  )
                GROUP BY p.id, p.patient_no, p.patient_name, p.medical_insurance_no, a.dept_id
                ORDER BY (p.medical_insurance_no IS NOT NULL AND p.medical_insurance_no <> '') DESC,
                         last_visit_time DESC
                LIMIT %d
                """.formatted(predicate, safeLimit);
        try (Connection conn = connect();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < args.size(); i++) {
                ps.setString(i + 1, args.get(i));
            }
            List<ChronicCandidate> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new ChronicCandidate(
                            rs.getLong("patient_id"),
                            rs.getString("patient_no"),
                            rs.getString("patient_name"),
                            rs.getString("medical_insurance_no"),
                            rs.getString("icd_code"),
                            rs.getString("icd_name"),
                            rs.getLong("dept_id"),
                            rs.getString("dept_name"),
                            rs.getString("doctor_name"),
                            rs.getDate("diagnose_date") == null ? null
                                    : rs.getDate("diagnose_date").toLocalDate()));
                }
            }
            return out;
        } catch (SQLException e) {
            log.warn("直读 HIS 找慢特病候选患者失败（{}）：{}", codeRaw, e.getMessage());
            return List.of();
        }
    }

    /** 术式名 → ICD-9-CM3 编码缓存（仿真按术式名造单，编码必须回 HIS 字典取，不能空着上报医保）。 */
    private final Map<String, String> opCodeCache = new ConcurrentHashMap<>();

    /**
     * 按手术名称取 ICD-9-CM3 编码；取不到返回空串。
     *
     * <p>医保结算清单的 A07 规则（有手术治疗费用必须有手术编码）与 DRG 手术入组都靠这个码，
     * 所以手术申请单建单时就得带上，等到收台回写首页就已经来不及了。
     */
    public String operationCodeByName(String operationName) {
        if (!available() || operationName == null || operationName.isBlank()) {
            return "";
        }
        String cached = opCodeCache.get(operationName);
        if (cached != null) {
            return cached;
        }
        String sql = """
                SELECT op_code FROM sys_icd9cm3
                WHERE op_name = ? AND del_flag = 0 AND status = 1
                ORDER BY code_std DESC, id
                LIMIT 1
                """;
        String code = "";
        try (Connection conn = connect();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, operationName.trim());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    code = rs.getString("op_code");
                    if (code == null) {
                        code = "";
                    }
                }
            }
        } catch (SQLException e) {
            log.warn("直读 HIS 手术字典取「{}」编码失败：{}", operationName, e.getMessage());
            return "";
        }
        opCodeCache.put(operationName, code);
        return code;
    }

    /** 唯一口径：在岗员工 × 有效期覆盖今天的岗位 × 启用角色 × 启用账号。 */    private static final String SQL = """
            SELECT u.user_name, u.real_name, u.last_login_time,
                   e.id AS emp_id, e.emp_name, e.emp_code, e.emp_type, e.gender,
                   p.dept_id, e.dept_name, r.role_code, p.is_primary
            FROM sys_employee e
            JOIN sys_employee_post p ON p.employee_id = e.id
            JOIN sys_role r ON r.id = p.role_id
            LEFT JOIN sys_user u ON u.emp_id = e.id AND u.del_flag = 0 AND u.status = 1
            WHERE e.del_flag = 0 AND e.status = 1 AND e.employment_status = 1
              AND r.del_flag = 0 AND r.status = 1
              AND (p.effective_date IS NULL OR p.effective_date <= CURDATE())
              AND (p.expire_date IS NULL OR p.expire_date >= CURDATE())
            """;

    private List<Person> query(Collection<String> roleCodes, Integer staffType, Long deptId) {
        StringBuilder sql = new StringBuilder(SQL);
        List<Object> args = new ArrayList<>();
        if (roleCodes != null && !roleCodes.isEmpty()) {
            sql.append("  AND r.role_code IN (")
                    .append(roleCodes.stream().map(c -> "?").collect(java.util.stream.Collectors.joining(",")))
                    .append(")\n");
            args.addAll(roleCodes);
        }
        if (staffType != null) {
            sql.append("  AND r.staff_type = ?\n");
            args.add(staffType);
        }
        if (deptId != null && deptId > 0) {
            sql.append("  AND p.dept_id = ?\n");
            args.add(deptId);
        }
        sql.append(roleCodes == null || roleCodes.isEmpty()
                ? "ORDER BY e.dept_id, e.id, p.is_primary DESC\n"
                : "ORDER BY (u.user_name IS NULL), p.is_primary DESC, e.hire_date\n");
        try (Connection conn = connect();
             PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            for (int i = 0; i < args.size(); i++) {
                ps.setObject(i + 1, args.get(i));
            }
            ps.setMaxRows(MAX_ROWS);
            List<Person> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new Person(
                            rs.getString("user_name"),
                            rs.getString("real_name"),
                            rs.getLong("emp_id"),
                            rs.getString("emp_name"),
                            rs.getString("emp_code"),
                            rs.getInt("emp_type"),
                            rs.getInt("gender"),
                            rs.getLong("dept_id"),
                            rs.getString("dept_name"),
                            rs.getString("role_code"),
                            rs.getInt("is_primary") == 1,
                            rs.getString("last_login_time")));
                }
            }
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException("直读 HIS 人员目录失败：" + e.getMessage(), e);
        }
    }

    private Connection connect() throws SQLException {
        Connection conn = DriverManager.getConnection(url, username, password);
        try {
            conn.setReadOnly(true);
        } catch (SQLException ignored) {
            // 只读是提示性的，驱动不支持也不影响「只执行 SELECT」
        }
        return conn;
    }

    private void broken() {
        brokenUntil = System.currentTimeMillis() + TTL_MS;
    }

    /** 给日志/看板用的一行摘要。 */
    public Map<String, Object> snapshotSummary() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("available", available());
        List<Person> rows = snapshot();
        Set<Long> emps = new LinkedHashSet<>();
        Set<String> accounts = new LinkedHashSet<>();
        Map<String, Integer> byType = new LinkedHashMap<>();
        for (Person p : rows) {
            emps.add(p.empId());
            if (p.hasAccount()) {
                accounts.add(p.userName());
            }
            byType.merge(String.valueOf(p.empType()), 1, Integer::sum);
        }
        out.put("activeEmployees", emps.size());
        out.put("activeAccounts", accounts.size());
        out.put("postRows", rows.size());
        out.put("byEmpType", byType);
        return out;
    }

    /** 按员工 ID 找在岗档案行（多岗位时取主岗位那条）。 */
    public Person personOfEmployee(long empId) {
        Person fallback = null;
        for (Person p : snapshot()) {
            if (p.empId() != empId) {
                continue;
            }
            if (fallback == null || (!fallback.primary() && p.primary())) {
                fallback = p;
            }
        }
        return fallback;
    }

    /** 角色码 → 科室 → 账号：给排班这类「按科室登录本科室岗位」的调用方用。 */
    public Map<Long, String> accountsByDept(String roleCode) {
        Map<Long, String> out = new HashMap<>();
        for (Person p : peopleOfRole(roleCode, null)) {
            if (p.hasAccount()) {
                out.putIfAbsent(p.deptId(), p.userName());
            }
        }
        return out;
    }
}
