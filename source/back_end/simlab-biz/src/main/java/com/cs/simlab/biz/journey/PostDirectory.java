package com.cs.simlab.biz.journey;

import com.cs.simlab.biz.auth.AuthClient;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 岗位目录：回 HIS 查「某角色在某科室当前在岗的人，登录账号叫什么」。
 *
 * <p>仿真配置里写的是快照，HIS 的 sys_employee_post 才是活数据：人调岗、离职、换科室之后，
 * 配置不会自己跟着变。账号登录不上时按 role_code + dept_id 查一次在职员工，
 * 再按姓名对齐 sys_user 拿到账号，查到就顶上，查不到就照旧少这一个岗位。
 *
 * <p>两张表只能靠姓名对齐（员工档案不回传登录名）：/system/employee/listPage 出在岗员工姓名，
 * /system/user/listPage 出该科室账号。重名时取第一条，不猜。
 */
public final class PostDirectory {

    private static final Logger log = LoggerFactory.getLogger(PostDirectory.class);

    private final JsonHttp http;
    private final AuthClient auth;
    private final String username;
    private final String password;

    /** HIS 库直读目录（可空）：有就省掉两段分页 + 按姓名对齐。 */
    private final HisDbDirectory hisDb;

    /** admin 令牌：第一次要用的时候才登录，跟主流程的会话分开，互不影响。 */
    private String token;
    /**
     * 目录查询失败后暂停自动补位的截止时刻。
     *
     * <p>早先是一失败就永久停用（broken=true），HIS 起晚了几分钟，整个进程剩下的时间都不再补位，
     * 人手不够的单子只能干等重启。改成按 TTL 恢复：HIS 缓过来就继续用。
     */
    private long brokenUntil;

    /**
     * 员工/账号目录的缓存有效期。
     *
     * <p>这两份数据是 HIS 的人事数据，仿真只借来登录，不该在自己的内存里当成永久事实：
     * 医生离职、调科、新入职，HIS 一改，这里最迟 10 分钟跟上，不用重启仿真。
     */
    private static final long TTL_MS = 10 * 60 * 1000L;

    private final Map<String, List<Emp>> employees = new HashMap<>();
    private final Map<Long, Map<String, String>> usersByDept = new HashMap<>();
    private final Map<String, Long> employeesAt = new HashMap<>();
    private final Map<Long, Long> usersAt = new HashMap<>();

    public PostDirectory(JsonHttp http, AuthClient auth, String username, String password) {
        this(http, auth, username, password, null);
    }

    /**
     * @param hisDb HIS 库直读目录；给了就优先直读（一条 SQL 同时带姓名 + 账号 + 科室 + 角色），
     *              没配库或库不可用时退回接口那套「员工表 + 账号表按姓名对齐」
     */
    public PostDirectory(JsonHttp http, AuthClient auth, String username, String password, HisDbDirectory hisDb) {
        this.http = http;
        this.auth = auth;
        this.username = username;
        this.password = password;
        this.hisDb = hisDb;
    }

    /**
     * 按角色码（+ 科室）找当前在岗人员的登录账号。
     *
     * @param deptId  为 null 时不限科室，取该角色第一个能对上账号的在职员工
     * @param exclude 已经在用的账号，跳过，避免同一个账号被重复顶到两个岗位上
     * @return 查不到返回 null
     */
    public String findUsername(String roleCode, Long deptId, String exclude) {
        if (System.currentTimeMillis() < brokenUntil || roleCode == null || roleCode.isBlank()) {
            return null;
        }
        try {
            if (hisDb != null && hisDb.available()) {
                for (HisDbDirectory.Person p : hisDb.peopleOfRole(roleCode, deptId)) {
                    String user = p.userName();
                    if (user != null && !user.isBlank() && !user.equals(exclude)) {
                        return user;
                    }
                }
            }
            for (Emp emp : employees(roleCode, deptId)) {
                String user = usersOf(emp.deptId).get(emp.name);
                if (user != null && !user.isBlank() && !user.equals(exclude)) {
                    return user;
                }
            }
        } catch (RuntimeException e) {
            brokenUntil = System.currentTimeMillis() + TTL_MS;
            log.warn("岗位目录查询不可用，{} 分钟内不再自动补位：{}", TTL_MS / 60000, e.getMessage());
        }
        return null;
    }

    private List<Emp> employees(String roleCode, Long deptId) {
        String key = roleCode + "@" + (deptId == null ? "" : deptId);
        List<Emp> cached = employees.get(key);
        Long at = employeesAt.get(key);
        if (cached != null && at != null && System.currentTimeMillis() - at < TTL_MS) {
            return cached;
        }
        StringBuilder path = new StringBuilder("/system/employee/listPage")
                .append("?employmentStatus=1&status=1&pageNum=1&pageSize=100&roleCode=").append(roleCode);
        if (deptId != null && deptId > 0) {
            path.append("&deptId=").append(deptId);
        }
        CallResult r = http.get(path.toString(), token());
        if (r.bizCode() != 200) {
            throw new IllegalStateException("取在岗员工失败：code=" + r.bizCode() + " " + r.message());
        }
        List<Emp> out = new ArrayList<>();
        for (JsonNode n : r.data().path("records")) {
            String name = n.path("empName").asText("");
            long empDept = n.path("deptId").asLong(0);
            if (!name.isBlank() && empDept > 0) {
                out.add(new Emp(name, empDept));
            }
        }
        employees.put(key, out);
        employeesAt.put(key, System.currentTimeMillis());
        return out;
    }

    /** 科室下的登录账号：姓名 → 账号。同样按 TTL 过期，HIS 里新增账号能跟上。 */
    private Map<String, String> usersOf(long deptId) {
        Map<String, String> cached = usersByDept.get(deptId);
        Long at = usersAt.get(deptId);
        if (cached != null && at != null && System.currentTimeMillis() - at < TTL_MS) {
            return cached;
        }
        ObjectNode body = http.mapper().createObjectNode();
        body.put("deptId", deptId);
        body.put("status", 1);
        body.put("pageNum", 1);
        body.put("pageSize", 200);
        CallResult r = http.post("/system/user/listPage", token(), body.toString());
        if (r.bizCode() != 200) {
            throw new IllegalStateException("取科室账号失败：code=" + r.bizCode() + " " + r.message());
        }
        Map<String, String> out = new HashMap<>();
        for (JsonNode n : r.data().path("records")) {
            String realName = n.path("realName").asText("");
            String user = n.path("userName").asText("");
            if (!realName.isBlank() && !user.isBlank()) {
                out.putIfAbsent(realName, user);
            }
        }
        usersByDept.put(deptId, out);
        usersAt.put(deptId, System.currentTimeMillis());
        return out;
    }

    private String token() {
        if (token == null || token.isBlank()) {
            token = auth.login(username, password).token();
        }
        return token;
    }

    /** 一个在职员工：姓名 + 岗位所在科室。 */
    private record Emp(String name, long deptId) {
    }
}