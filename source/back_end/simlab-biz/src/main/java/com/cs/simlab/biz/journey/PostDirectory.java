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

    /** admin 令牌：第一次要用的时候才登录，跟主流程的会话分开，互不影响。 */
    private String token;
    /** 查询接口不可用（没这个接口、没这个权限、HIS 没起来）时直接停用，别每个岗位都去撞一次。 */
    private boolean broken;

    private final Map<String, List<Emp>> employees = new HashMap<>();
    private final Map<Long, Map<String, String>> usersByDept = new HashMap<>();

    public PostDirectory(JsonHttp http, AuthClient auth, String username, String password) {
        this.http = http;
        this.auth = auth;
        this.username = username;
        this.password = password;
    }

    /**
     * 按角色码（+ 科室）找当前在岗人员的登录账号。
     *
     * @param deptId  为 null 时不限科室，取该角色第一个能对上账号的在职员工
     * @param exclude 已经在用的账号，跳过，避免同一个账号被重复顶到两个岗位上
     * @return 查不到返回 null
     */
    public String findUsername(String roleCode, Long deptId, String exclude) {
        if (broken || roleCode == null || roleCode.isBlank()) {
            return null;
        }
        try {
            for (Emp emp : employees(roleCode, deptId)) {
                String user = usersOf(emp.deptId).get(emp.name);
                if (user != null && !user.isBlank() && !user.equals(exclude)) {
                    return user;
                }
            }
        } catch (RuntimeException e) {
            broken = true;
            log.warn("岗位目录查询不可用，本次运行不再自动补位：{}", e.getMessage());
        }
        return null;
    }

    private List<Emp> employees(String roleCode, Long deptId) {
        String key = roleCode + "@" + (deptId == null ? "" : deptId);
        List<Emp> cached = employees.get(key);
        if (cached != null) {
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
        return out;
    }

    /** 科室下的登录账号：姓名 → 账号。 */
    private Map<String, String> usersOf(long deptId) {
        Map<String, String> cached = usersByDept.get(deptId);
        if (cached != null) {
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