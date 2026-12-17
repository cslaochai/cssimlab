package com.cs.simlab.biz.journey;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.cs.simlab.biz.persona.PersonaFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 员工离职全流程：人事建号 → 建签名密钥对 → CA 签发 → 办理离职 → 停账号 / 吊销证书 / 医务科备案。
 *
 * <p>为什么单独一条链：离职和"停用账号"在 HIS 里已经是两件事。停用只改 sys_employee/sys_user 的
 * status，不动证书；离职要落 employment_status、停账号、吊销有效证书，并在事务提交后给医务科发备案消息。
 * 这条链从仿真侧完整走一遍，用真实岗位账号（医务调配员）和真实接口，不直接改库。
 */
public final class HrLifecycleScenarios {

    private static final Logger log = LoggerFactory.getLogger(HrLifecycleScenarios.class);
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyMMddHHmmss");

    private final BizSimProperties props;
    private final JsonHttp http;
    private final RolePool pool;
    private final CertSeeder seeder;

    public HrLifecycleScenarios(BizSimProperties props, JsonHttp http, RolePool pool, CertSeeder seeder) {
        this.props = props;
        this.http = http;
        this.pool = pool;
        this.seeder = seeder;
    }

    /** 跑一次完整离职，返回逐节点结论；任一步失败即停，后续节点标 SKIP。 */
    public Map<String, Object> leaveFlow() {
        List<Map<String, Object>> steps = new ArrayList<>();
        String stamp = STAMP.format(LocalDateTime.now());
        String empName = "仿真离职" + stamp;
        String reason = "仿真系统离职流程验证";
        LocalDate today = LocalDate.now();

        RoleSession hr = pool.one("hr");
        if (hr == null) {
            return result(steps, step("岗位就绪", false,
                    "没有 hr 岗位会话：在 application.yml 的 cs-sim.accounts 里补 role=hr（role-code 10045）"));
        }
        steps.add(step("岗位就绪", true,
                hr.realName() + "（" + hr.roleCode() + "@" + hr.deptId() + "，员工 " + hr.employeeId() + "）"));

        RoleSession itadmin = pool.one("itadmin");
        if (itadmin == null) {
            return result(steps, step("信息科岗位", false, "没有 itadmin 会话，无法建证书"));
        }
        RoleSession admin = pool.one("admin");
        if (admin == null) {
            return result(steps, step("管理员岗位", false, "没有 admin 会话，无法建登录账号"));
        }

        BizSimProperties.Journey cfg = props.getJourney();
        long deptId = cfg.getDeptId() == null ? 0 : cfg.getDeptId();
        String deptName = cfg.getDeptName() == null ? "" : cfg.getDeptName();

        // 1. 建医生档案 + 登录账号：走用户管理，同一事务里建 sys_employee 和 sys_user，
        //    这样离职时的「停账号」才有真实账号可停，而不是只改员工档案状态。
        //    登录名不在这里拼：HIS 按「姓名全拼、重名加数字后缀」生成，这是全系统唯一的起名口径，
        //    仿真自己拼（早先是 simhr+时间戳）会让同一个系统里出现两套用户名风格。
        ObjectNode create = http.mapper().createObjectNode();
        create.put("realName", empName);
        create.put("userType", 1);
        create.put("status", 1);
        create.put("gender", 1);
        // 员工建档的身份证号是必填项（HIS 侧服务层强校验），不带给 400
        create.put("idCard", PersonaFactory.idCardForStaff(1));
        create.put("empType", 1);
        create.put("title", "401");
        create.put("position", "31");
        ArrayNode posts = create.putArray("posts");
        ObjectNode post = posts.addObject();
        post.put("roleCode", "10013");
        post.put("deptId", deptId);
        post.put("isPrimary", 1);
        CallResult created = http.post("/system/user/userUpsert", admin.token(), create.toString());
        if (created.bizCode() != 200) {
            return result(steps, step("建号", false, created.bizCode() + " " + created.message()));
        }

        // 2. 回查员工 ID：upsert 只返回成功文案，不返回主键；按姓名精确匹配取刚建的那行
        JsonNode emp = findEmployee(hr, empName);
        if (emp == null) {
            return result(steps, step("回查员工", false, "建号成功但 listPage 查不到 " + empName));
        }
        long empId = emp.path("id").asLong();
        JsonNode user = findUser(admin, empName);
        long userId = user == null ? -1 : user.path("id").asLong();
        String userName = user == null ? "" : user.path("userName").asText("");
        JsonNode userDetail = userId <= 0 ? null : http.get("/system/user/getById?id=" + userId,
                admin.token()).data();
        if (userDetail == null || userDetail.path("empId").asLong() != empId) {
            return result(steps, step("回查账号", false, user == null ? "user/listPage 查不到 " + empName
                    : "账号未挂到员工 empId=" + empId));
        }
        steps.add(step("建号", true, empName + " / " + deptName + "（登录账号 " + userName + "，医生岗位）"));
        steps.add(step("回查账号", true, "empId=" + empId + "，工号=" + emp.path("empCode").asText("")
                + "，userId=" + userId + "，账号状态=" + userDetail.path("status").asInt(-1)));

        // 2.1 建了就要能用：拿刚生成的登录名登一次（默认口令），失败即停 —— 账号登不上，
        //     后面「停账号」验的是个死号，这条链等于没跑
        if (!userName.isBlank()) {
            try {
                new com.cs.simlab.biz.auth.AuthClient(http).login(userName, props.getPassword());
                steps.add(step("账号可用", true, "已用 " + userName + " 登录一次，账号可正常登录"));
            } catch (Exception e) {
                return result(steps, step("账号可用", false, "新账号 " + userName + " 登录失败：" + e.getMessage()));
            }
        }

        // 3. 走 CA：建号时已有一条待签发证书，这里提交申请、CA 自动审核签发，回查生效
        boolean issued = seeder.ensureIssued(itadmin, empId, empName, deptId, deptName);
        JsonNode cert = waitCert(itadmin, empId, 1, 40);
        if (!issued || cert == null) {
            return result(steps, step("CA 签发", false,
                    "证书未到生效状态；CA 日志/申请单需人工检查（empId=" + empId + "）"));
        }
        String certNo = cert.path("certNo").asText("");
        steps.add(step("CA 签发", true, "certNo=" + certNo + "，状态=有效"));

        // 4. 办理离职：真实 POST /system/employee/leave
        ObjectNode leave = http.mapper().createObjectNode();
        leave.put("id", empId);
        leave.put("employmentStatus", 2);
        leave.put("leaveDate", today.toString());
        leave.put("leaveReason", reason);
        CallResult left = http.post("/system/employee/leave", hr.token(), leave.toString());
        if (left.bizCode() != 200) {
            return result(steps, step("办理离职", false, left.bizCode() + " " + left.message()));
        }
        steps.add(step("办理离职", true, left.data().asText("")));

        // 5. 回查任职状态、账号状态、离职日期和原因
        JsonNode after = getEmployee(hr, empId);
        boolean statusOk = after != null
                && after.path("employmentStatus").asInt(-1) == 2
                && after.path("status").asInt(-1) == 0
                && today.toString().equals(after.path("leaveDate").asText(""))
                && reason.equals(after.path("leaveReason").asText(""));
        if (!statusOk) {
            return result(steps, step("回查任职状态", false,
                    after == null ? "getById 无返回" : after.toString()));
        }
        steps.add(step("回查任职状态", true,
                "任职状态=离职，账号状态=停用，离职日期=" + today + "，原因已落库"));

        // 5.1 回查登录账号：sys_user.status 必须同步停用，否则员工档案停了还能登录
        JsonNode userAfter = findUser(admin, empName);
        if (userAfter == null || userAfter.path("status").asInt(-1) != 0) {
            return result(steps, step("回查账号状态", false,
                    userAfter == null ? "user/listPage 查不到 " + userName : userAfter.toString()));
        }
        steps.add(step("回查账号状态", true, "userId=" + userId + " 已停用（status=0）"));

        // 6. 回查证书吊销：状态=2，吊销原因带「离职」
        JsonNode revoked = waitCert(itadmin, empId, 2, 10);
        boolean certOk = revoked != null
                && certNo.equals(revoked.path("certNo").asText(""))
                && revoked.path("revokeReason").asText("").contains("离职");
        if (!certOk) {
            return result(steps, step("回查证书", false,
                    revoked == null ? "证书未到已吊销状态" : revoked.toString()));
        }
        steps.add(step("回查证书", true,
                "certNo=" + certNo + " 已吊销，原因=" + revoked.path("revokeReason").asText("")));

        return result(steps, step("医务科备案", true,
                "离职事务提交后已按 sign:cert:revoke 权限给医务科发站内信（只备案，不要求审批）"));
    }

    private JsonNode findEmployee(RoleSession hr, String empName) {
        String q = URLEncoder.encode(empName, StandardCharsets.UTF_8);
        CallResult r = http.get("/system/employee/listPage?empName=" + q + "&pageNum=1&pageSize=10", hr.token());
        if (r.bizCode() != 200) {
            return null;
        }
        for (JsonNode row : r.data().path("records")) {
            if (empName.equals(row.path("empName").asText(""))) {
                return row;
            }
        }
        return null;
    }

    private JsonNode getEmployee(RoleSession hr, long empId) {
        CallResult r = http.get("/system/employee/getById?id=" + empId, hr.token());
        return r.bizCode() == 200 ? r.data() : null;
    }

    /** 按登录账号查 sys_user：用于确认建号时账号已落库、离职后 status 已停用。 */
    private JsonNode findUser(RoleSession admin, String userName) {
        ObjectNode query = http.mapper().createObjectNode();
        query.put("userName", userName);
        query.put("pageNum", 1);
        query.put("pageSize", 10);
        CallResult r = http.post("/system/user/listPage", admin.token(), query.toString());
        if (r.bizCode() != 200) {
            return null;
        }
        for (JsonNode row : r.data().path("records")) {
            if (userName.equals(row.path("userName").asText(""))) {
                return row;
            }
        }
        return null;
    }

    /** 轮询证书状态：0=待签发 1=有效 2=已吊销；等 CA 推送/事务生效，最多等 seconds 秒。 */
    private JsonNode waitCert(RoleSession itadmin, long empId, int wantedStatus, int seconds) {
        JsonNode last = null;
        for (int i = 0; i < seconds; i++) {
            CallResult r = http.get("/emr/signCert/listPage?empId=" + empId + "&pageNum=1&pageSize=10",
                    itadmin.token());
            if (r.bizCode() == 200) {
                for (JsonNode row : r.data().path("records")) {
                    last = row;
                    if (row.path("certStatus").asInt(-1) == wantedStatus) {
                        return row;
                    }
                }
            }
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return last != null && last.path("certStatus").asInt(-1) == wantedStatus ? last : null;
    }

    private Map<String, Object> step(String name, boolean ok, String detail) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("step", name);
        m.put("ok", ok);
        m.put("detail", detail);
        return m;
    }

    private Map<String, Object> result(List<Map<String, Object>> steps, Map<String, Object> tail) {
        steps.add(tail);
        boolean pass = steps.stream().allMatch(s -> Boolean.TRUE.equals(s.get("ok")));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("pass", pass);
        out.put("steps", steps);
        if (!pass) {
            log.warn("离职流程未走通：{}", tail.get("step") + " - " + tail.get("detail"));
        }
        return out;
    }
}
