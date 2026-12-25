package com.cs.simlab.biz.journey;

import com.cs.simlab.biz.config.BizSimProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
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
        return new HisDbDirectory(cfg.getUrl(), cfg.getUsername(), cfg.getPassword());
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
            List<Person> rows = query(roleCode, deptId == null || deptId <= 0 ? null : deptId);
            byRole.put(key, new Cached<>(rows, System.currentTimeMillis()));
            return rows;
        } catch (RuntimeException e) {
            broken();
            log.warn("直连 HIS 库取 {} 在岗人员失败，{} 分钟内不再直读：{}", roleCode, TTL_MS / 60000, e.getMessage());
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
            List<Person> rows = query(null, null);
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

    private List<Person> query(String roleCode, Long deptId) {
        StringBuilder sql = new StringBuilder(SQL);
        List<Object> args = new ArrayList<>();
        if (roleCode != null && !roleCode.isBlank()) {
            sql.append("  AND r.role_code = ?\n");
            args.add(roleCode);
        }
        if (deptId != null && deptId > 0) {
            sql.append("  AND p.dept_id = ?\n");
            args.add(deptId);
        }
        sql.append(roleCode == null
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
