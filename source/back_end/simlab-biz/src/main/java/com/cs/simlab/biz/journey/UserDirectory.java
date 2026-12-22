package com.cs.simlab.biz.journey;

import com.cs.simlab.biz.auth.AuthClient;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * HIS 账号目录：仿真进程启动时先把「用户管理」里的全量账号与在职员工拉下来缓存。
 *
 * <p>为什么第一步就拉：账号是 HIS 自己发出去的，谁有账号、谁真在岗、谁的岗位在哪个科室，
 * 只有 HIS 知道。仿真里写死的 accounts 只是快照，人调岗、新入职、离职之后就对不上，
 * 结果就是「仿真造了一堆账号，谁也没登过」。这里按接口取一次全量，后面挑人登录都从这份缓存里来。
 *
 * <p>口径：{@code /system/user/listPage} 分页取全部账号；{@code /system/employee/listPage}
 * 取在职员工并带上岗位（posts）。两张表靠 {@code sys_user.emp_id ↔ sys_employee.id} 合并——
 * 不再像 {@link PostDirectory} 那样只能按姓名对，重名不会串号。
 *
 * <p>缓存是进程级的：HIS 的人事数据一天里变化有限，开局拉一次即可；
 * 要刷新就重启仿真（或等岗位池重建时 {@code RolePool} 会再拉一次）。
 */
public final class UserDirectory {

    private static final Logger log = LoggerFactory.getLogger(UserDirectory.class);

    /** 每页条数：HIS 的 PageParam 上限是 200，超过会被夹到 200。 */
    private static final int PAGE_SIZE = 200;

    /** 一条登录账号。 */
    public record Account(String userName, String realName, long empId, int status, String lastLogin) {
        /** 从未登录过：HIS 里 last_login_time 为空就是没登过。 */
        public boolean neverLogged() {
            return lastLogin == null || lastLogin.isBlank();
        }
    }

    /** 一位在职员工（账号可能为空：只建档没建号）。 */
    public record Staff(long empId, String empName, String empCode, int empType,
                        long deptId, String deptName, String userName, Set<String> roleCodes) {
        public boolean hasRole(String roleCode) {
            return roleCodes != null && roleCodes.contains(roleCode);
        }
    }

    private final List<Account> accounts;
    private final List<Staff> staff;
    private final Map<String, Staff> staffByUserName;

    private UserDirectory(List<Account> accounts, List<Staff> staff) {
        this.accounts = accounts;
        this.staff = staff;
        Map<String, Staff> byUser = new LinkedHashMap<>();
        for (Staff s : staff) {
            if (s.userName() != null && !s.userName().isBlank()) {
                byUser.putIfAbsent(s.userName(), s);
            }
        }
        this.staffByUserName = byUser;
    }

    /**
     * 优先直连 HIS 库组建目录，库不可用才回落到接口。
     *
     * <p>接口那条路要按页拉「全量账号 + 在职员工」，一页 200 条、上限 50 页，且离职/停岗口径由接口自己拼；
     * 库直读是一条 SQL，口径写在 SQL 里（在岗 + 岗位有效期覆盖今天 + 账号启用），漏不了人也解释得清。
     * 见 {@link HisDbDirectory}。
     */
    public static UserDirectory load(JsonHttp http, AuthClient auth, String username, String password,
                                     HisDbDirectory db) {
        if (db != null && db.available()) {
            try {
                List<HisDbDirectory.Person> rows = db.snapshot();
                if (!rows.isEmpty()) {
                    return fromDb(rows);
                }
                log.warn("HIS 库里没有任何在岗人员（账号/岗位全空），退回接口目录");
            } catch (RuntimeException e) {
                log.warn("人员目录直读 HIS 库失败，退回接口：{}", e.getMessage());
            }
        }
        return load(http, auth, username, password);
    }

    /** 库里的「在岗员工 × 岗位 × 账号」行 → 账号清单 + 员工档案（多岗位合并成一条 Staff）。 */
    private static UserDirectory fromDb(List<HisDbDirectory.Person> rows) {
        List<Account> accounts = new ArrayList<>();
        Map<String, Account> accountByName = new LinkedHashMap<>();
        Map<Long, StaffBuilder> staff = new LinkedHashMap<>();
        int enabled = 0;
        int never = 0;
        for (HisDbDirectory.Person p : rows) {
            if (p.hasAccount()) {
                Account a = accountByName.get(p.userName());
                if (a == null) {
                    String realName = p.realName() == null || p.realName().isBlank() ? p.empName() : p.realName();
                    a = new Account(p.userName(), realName, p.empId(), 1, p.lastLoginTime());
                    accountByName.put(p.userName(), a);
                    accounts.add(a);
                    enabled++;
                    if (a.neverLogged()) {
                        never++;
                    }
                }
            }
            StaffBuilder b = staff.get(p.empId());
            if (b == null) {
                b = new StaffBuilder(p.empId(), p.empName(), p.empCode(), p.empType(),
                        p.deptId(), p.deptName(), p.hasAccount() ? p.userName() : null);
                staff.put(p.empId(), b);
            }
            if (p.primary() && b.deptId <= 0) {
                b.deptId = p.deptId();
                b.deptName = p.deptName();
            }
            if (b.userName == null && p.hasAccount()) {
                b.userName = p.userName();
            }
            if (p.roleCode() != null && !p.roleCode().isBlank()) {
                b.roles.add(p.roleCode());
            }
        }
        List<Staff> list = new ArrayList<>(staff.size());
        Map<Integer, Integer> byType = new LinkedHashMap<>();
        for (StaffBuilder b : staff.values()) {
            list.add(new Staff(b.empId, b.empName, b.empCode, b.empType, b.deptId, b.deptName, b.userName, b.roles));
            byType.merge(b.empType, 1, Integer::sum);
        }
        UserDirectory dir = new UserDirectory(accounts, list);
        log.info("HIS 人员目录已按库直读缓存：账号 {} 个（启用 {}，从未登录 {}），在岗员工 {} 人（按类型 {}）",
                accounts.size(), enabled, never, list.size(), byType);
        return dir;
    }

    /** 建档用的可变壳：一条员工可能挂多条岗位，合并完再转成不可变 Staff。 */
    private static final class StaffBuilder {
        final long empId;
        final String empName;
        final String empCode;
        final int empType;
        long deptId;
        String deptName;
        String userName;
        final Set<String> roles = new LinkedHashSet<>();

        StaffBuilder(long empId, String empName, String empCode, int empType,
                     long deptId, String deptName, String userName) {
            this.empId = empId;
            this.empName = empName;
            this.empCode = empCode;
            this.empType = empType;
            this.deptId = deptId;
            this.deptName = deptName;
            this.userName = userName;
        }
    }

    /**
     * 拉全量账号 + 在职员工并缓存；HIS 不可用时返回空目录，不抛异常（仿真照旧靠 yml 账号跑）。
     */
    public static UserDirectory load(JsonHttp http, AuthClient auth, String username, String password) {
        if (username == null || username.isBlank()) {
            return empty();
        }
        try {
            String token = auth.login(username, password).token();
            List<JsonNode> userRows = paged(http, token, "/system/user/listPage", null);
            List<JsonNode> empRows = paged(http, token, "/system/employee/listPage",
                    "?employmentStatus=1&status=1");

            Map<Long, String> userByEmp = new LinkedHashMap<>();
            List<Account> accounts = new ArrayList<>();
            int enabled = 0;
            int never = 0;
            for (JsonNode n : userRows) {
                String userName = n.path("userName").asText("");
                String realName = n.path("realName").asText("");
                long empId = n.path("empId").asLong(0);
                int status = n.path("status").asInt(1);
                String last = n.path("lastLoginTime").asText("");
                if (userName.isBlank()) {
                    continue;
                }
                Account a = new Account(userName, realName, empId, status, last);
                accounts.add(a);
                if (status == 1) {
                    enabled++;
                }
                if (a.neverLogged()) {
                    never++;
                }
                if (empId > 0) {
                    userByEmp.putIfAbsent(empId, userName);
                }
            }

            List<Staff> staff = new ArrayList<>();
            Map<Integer, Integer> byType = new LinkedHashMap<>();
            for (JsonNode n : empRows) {
                long empId = n.path("id").asLong(0);
                String empName = n.path("empName").asText("");
                if (empId <= 0 || empName.isBlank()) {
                    continue;
                }
                Set<String> roles = new LinkedHashSet<>();
                for (JsonNode p : n.path("posts")) {
                    String rc = p.path("roleCode").asText("");
                    if (!rc.isBlank()) {
                        roles.add(rc);
                    }
                }
                int empType = n.path("empType").asInt(0);
                staff.add(new Staff(empId, empName, n.path("empCode").asText(""), empType,
                        n.path("deptId").asLong(0), n.path("deptName").asText(""),
                        userByEmp.get(empId), roles));
                byType.merge(empType, 1, Integer::sum);
            }

            UserDirectory dir = new UserDirectory(accounts, staff);
            log.info("HIS 账号目录已缓存：账号 {} 个（启用 {}，从未登录 {}），在职员工 {} 人（按类型 {}）",
                    accounts.size(), enabled, never, staff.size(), byType);
            return dir;
        } catch (RuntimeException e) {
            log.warn("HIS 账号目录拉取失败，本轮退回配置账号：{}", e.getMessage());
            return empty();
        }
    }

    /**
     * 从未登录过的护士账号（按科室去重），用于启动后补登进护理岗位池。
     *
     * @param limit 最多返回几条；≤0 表示不限
     */
    public List<Staff> nursesNeverLogged(int limit) {
        List<Staff> out = new ArrayList<>();
        Set<Long> depts = new LinkedHashSet<>();
        for (Account a : accounts) {
            if (!a.neverLogged() || a.status() != 1 || a.empId() <= 0) {
                continue;
            }
            Staff s = staffByEmpId(a.empId());
            if (s == null || s.empType() != 2 || s.userName() == null || s.userName().isBlank()) {
                continue;
            }
            if (!s.hasRole("10014") && !s.hasRole("10020") && !s.hasRole("10021")
                    && !s.hasRole("10056") && !s.hasRole("10057")) {
                continue;
            }
            // 一个科室先补一个，别让同一病区把配额吃满
            if (!depts.add(s.deptId())) {
                continue;
            }
            out.add(s);
            if (limit > 0 && out.size() >= limit) {
                break;
            }
        }
        return out;
    }

    /** 按员工 ID 找在职档案。 */
    public Staff staffByEmpId(long empId) {
        for (Staff s : staff) {
            if (s.empId() == empId) {
                return s;
            }
        }
        return null;
    }

    /** 按登录名找在职档案（没有即不在岗/已删档）。 */
    public Staff staffByUserName(String userName) {
        return userName == null ? null : staffByUserName.get(userName);
    }

    /** 账号全量（只读）。 */
    public List<Account> accounts() {
        return List.copyOf(accounts);
    }

    /** 在职员工全量（只读）。 */
    public List<Staff> staff() {
        return List.copyOf(staff);
    }

    public boolean isEmpty() {
        return accounts.isEmpty() && staff.isEmpty();
    }

    /** 分页拉全量：接口一页最多 200，靠 total/pageSize 循环到取完。 */
    private static List<JsonNode> paged(JsonHttp http, String token, String path, String querySuffix) {
        List<JsonNode> out = new ArrayList<>();
        int pageNum = 1;
        int pages = 1;
        while (pageNum <= pages && pageNum <= 50) {
            String path2;
            if (querySuffix == null) {
                ObjectNode body = http.mapper().createObjectNode();
                body.put("pageNum", pageNum);
                body.put("pageSize", PAGE_SIZE);
                CallResult r = http.post(path, token, body.toString());
                if (r.bizCode() != 200) {
                    throw new IllegalStateException("取目录失败 " + path + "：code=" + r.bizCode() + " " + r.message());
                }
                pages = Math.max(1, r.data().path("pages").asInt(1));
                for (JsonNode n : r.data().path("records")) {
                    out.add(n);
                }
                pageNum++;
                continue;
            }
            path2 = path + querySuffix + "&pageNum=" + pageNum + "&pageSize=" + PAGE_SIZE;
            CallResult r = http.get(path2, token);
            if (r.bizCode() != 200) {
                throw new IllegalStateException("取目录失败 " + path2 + "：code=" + r.bizCode() + " " + r.message());
            }
            pages = Math.max(1, r.data().path("pages").asInt(1));
            for (JsonNode n : r.data().path("records")) {
                out.add(n);
            }
            pageNum++;
        }
        return out;
    }

    private static UserDirectory empty() {
        return new UserDirectory(List.of(), List.of());
    }
}
