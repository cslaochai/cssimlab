package com.cs.simlab.biz.journey;

import com.cs.simlab.biz.auth.AuthClient;
import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 护理花名册补齐：给多病区科室按「病区数 × 2」补足在职护士，让第二、三个病区也排得上班。
 *
 * <p>背景：HIS 护士只挂到科室，一个科室 N 个病区时，排班按科室护士池拆分（主病区留总人力 −
 * 每分病区 2 人，分病区各 2 人够前后夜）。花名册编制普遍只有 2 人/科室，只够一个病区，
 * 二、三病区被记「人力不够」跳过。本服务按缺口补造护士档案、护士岗位与登录账号。
 *
 * <p>造人走真实接口：管理员账号调 {@code /system/user/userUpsert}，同一事务建 sys_user +
 * sys_employee + sys_employee_post；工号、默认口令由后端生成，仿真不直连数据库。
 *
 * <p>幂等：先统计本科室现有在职护士（10014 有效岗位），只补缺额；重复跑不会重复建人。
 */
public final class NurseRosterTopUpService {

    private static final Logger log = LoggerFactory.getLogger(NurseRosterTopUpService.class);

    /** 护士角色码。 */
    private static final String ROLE_NURSE = "10014";
    /** 护理调配员角色码（全院数据范围，持有 org:employee:add 建档/改档权限）。 */
    private static final String ROLE_DISPATCHER = "10044";
    /** 每个病区至少留 2 名护士（前后夜各一）。 */
    private static final int PER_WARD = 2;

    /** 护士职称码（对齐现有花名册：105 护师 / 106 护士 / 203 主管护师）。 */
    private static final String[] TITLES = {"105", "106", "203"};
    /** 职位码 15 = 护士。 */
    private static final String POSITION_NURSE = "15";
    /** 学历 4 = 大专。 */
    private static final String EDUCATION_COLLEGE = "4";

    private static final String[] SURNAMES = {
            "王", "李", "张", "刘", "陈", "杨", "赵", "黄", "周", "吴",
            "徐", "孙", "马", "朱", "胡", "郭", "何", "林", "罗", "郑",
            "梁", "谢", "宋", "唐", "许", "韩", "冯", "邓", "曹", "彭"};
    private static final String[] GIVEN_NAMES = {
            "琴", "云", "婕", "颖", "婷", "君", "晴", "思", "涵", "静",
            "晶", "琳", "洁", "敏", "雪", "蓉", "薇", "彤", "璐", "瑶",
            "娜", "娟", "萍", "艳", "芳", "莉", "秀", "兰", "慧", "燕"};
    private static final String[] PHONE_PREFIX = {
            "135", "136", "137", "138", "139", "150", "151", "152", "158", "159", "186", "187", "188"};

    private final BizSimProperties props;
    private final JsonHttp http;
    private final AuthClient auth;
    private final ObjectMapper mapper = new ObjectMapper();

    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile String phase = "idle";
    private volatile int deptsDone;
    private volatile int deptsTotal;
    private volatile Map<String, Object> lastRun = new LinkedHashMap<>();

    public NurseRosterTopUpService(BizSimProperties props, JsonHttp http) {
        this.props = props;
        this.http = http;
        this.auth = new AuthClient(http);
    }

    // ───────────────────────── 对外入口 ─────────────────────────

    /** 后台跑：起一条虚拟线程，进度走 status()。 */
    public Map<String, Object> runAsync() {
        if (!props.getNurseRoster().isEnabled()) {
            return Map.of("code", 400, "message", "nurse-roster.enabled=false，未开启护理花名册补齐");
        }
        if (!running.compareAndSet(false, true)) {
            Map<String, Object> busy = new LinkedHashMap<>();
            busy.put("code", 409);
            busy.put("message", "上一轮补齐还没跑完（" + phase + " " + deptsDone + "/" + deptsTotal + "）");
            return busy;
        }
        Thread.ofVirtual().name("nurse-topup").start(() -> {
            try {
                run();
            } catch (Exception e) {
                log.warn("护理花名册补齐中断：{}", e.getMessage(), e);
                lastRun = result(500, e.getMessage());
            } finally {
                running.set(false);
                phase = "idle";
            }
        });
        Map<String, Object> started = new LinkedHashMap<>();
        started.put("code", 200);
        started.put("message", "已开始补齐护理花名册");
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

    /** 同步跑：逐多病区科室统计现有护士，按缺额补造。 */
    public Map<String, Object> run() {
        long t0 = System.currentTimeMillis();
        phase = "login";
        // 建档/改档走护理调配员会话（admin 会话没有 org:employee:add 权限码，跨科室改档会被 403）。
        var base = auth.login(props.getNurseRoster().getDispatcher(), props.getPassword());
        long dispatcherDept = 0;
        for (AuthClient.PostRef ref : auth.postList(base.token())) {
            if (ROLE_DISPATCHER.equals(ref.roleCode())) {
                dispatcherDept = ref.deptId();
                break;
            }
        }
        String dispatcherToken = auth.switchPost(base.token(), ROLE_DISPATCHER, dispatcherDept).token();

        phase = "load-wards";
        Map<Long, WardGroup> groups = loadWardGroups(dispatcherToken);
        Set<String> existingNames = new LinkedHashSet<>();
        List<Map<String, Object>> results = new ArrayList<>();
        deptsTotal = groups.size();
        deptsDone = 0;
        int totalCurrent = 0;
        int totalCreated = 0;
        int totalFailed = 0;

        for (Map.Entry<Long, WardGroup> e : groups.entrySet()) {
            long deptId = e.getKey();
            WardGroup group = e.getValue();
            phase = "dept " + deptId;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("deptId", String.valueOf(deptId));
            row.put("deptName", group.deptName());
            row.put("wards", group.wards());
            try {
                List<NurseRef> nurses = listNurses(dispatcherToken, deptId, existingNames);
                int current = 0;
                int patched = 0;
                for (NurseRef n : nurses) {
                    if (!n.nurse()) {
                        continue;
                    }
                    current++;
                    // 存量规整：护士岗位但档案类型被错标成医生(1)的，补回护士(2)，岗位保留不动。
                    if (n.empType() == null || n.empType() != 2) {
                        CallResult pr = patchEmpType(dispatcherToken, n.id());
                        if (pr.bizCode() == 200) {
                            patched++;
                        } else {
                            log.warn("规整护士类型失败：员工 {}（科室 {}）{}", n.id(), deptId, pr.message());
                        }
                    }
                }
                int target = group.wards() * PER_WARD;
                int lack = Math.max(0, target - current);
                row.put("current", current);
                row.put("patched", patched);
                row.put("target", target);
                row.put("lack", lack);
                totalCurrent += current;
                if (lack <= 0) {
                    row.put("status", "ok");
                    row.put("message", "编制已够");
                    results.add(row);
                    deptsDone++;
                    continue;
                }
                int created = 0;
                int failed = 0;
                List<String> names = new ArrayList<>();
                for (int i = 1; i <= lack; i++) {
                    String name = nextName(existingNames);
                    CallResult r = createNurse(dispatcherToken, deptId, name);
                    if (r.bizCode() == 200) {
                        created++;
                        existingNames.add(name);
                        names.add(name);
                    } else {
                        failed++;
                        log.warn("补护士失败：{}（科室 {}）{}", name, deptId, r.message());
                    }
                }
                totalCreated += created;
                totalFailed += failed;
                row.put("created", created);
                row.put("failed", failed);
                row.put("names", names);
                row.put("status", failed > 0 ? "partial" : "ok");
            } catch (Exception ex) {
                row.put("status", "error");
                row.put("message", ex.getMessage());
                totalFailed++;
                log.warn("科室 {} 补齐失败：{}", deptId, ex.getMessage());
            }
            results.add(row);
            deptsDone++;
        }

        Map<String, Object> summary = result(200, null);
        summary.put("depts", groups.size());
        summary.put("currentNurses", totalCurrent);
        summary.put("created", totalCreated);
        summary.put("failed", totalFailed);
        summary.put("elapsedMs", System.currentTimeMillis() - t0);
        summary.put("details", results);
        lastRun = summary;
        log.info("护理花名册补齐完成：{} 个多病区科室，补建 {} 人，失败 {}，耗时 {} ms",
                groups.size(), totalCreated, totalFailed, System.currentTimeMillis() - t0);
        return summary;
    }

    // ───────────────────────── 数据读取 ─────────────────────────

    /** 病区清单按科室分组：一个科室挂几个病区，计数即病区数。 */
    private Map<Long, WardGroup> loadWardGroups(String token) {
        CallResult r = http.get("/system/ward/selectList", token);
        requireOk(r, "取病区清单");
        Map<Long, WardGroup> out = new LinkedHashMap<>();
        for (JsonNode n : r.data()) {
            long deptId = n.path("deptId").asLong(0);
            if (deptId <= 0) {
                continue;
            }
            String deptName = n.path("deptName").asText("");
            WardGroup g = out.get(deptId);
            if (g == null) {
                out.put(deptId, new WardGroup(deptName, 1));
            } else {
                out.put(deptId, new WardGroup(g.deptName(), g.wards() + 1));
            }
        }
        return out;
    }

    /** 列出科室现有在职护士（10014 有效岗位），顺带把现有姓名收进查重集合。 */
    private List<NurseRef> listNurses(String token, long deptId, Set<String> existingNames) {
        CallResult r = http.get("/system/employee/listPage?deptId=" + deptId
                + "&pageNum=1&pageSize=200&status=1&employmentStatus=1", token);
        requireOk(r, "查科室员工");
        List<NurseRef> out = new ArrayList<>();
        for (JsonNode emp : r.data().path("records")) {
            boolean nurse = false;
            for (JsonNode p : emp.path("posts")) {
                if (ROLE_NURSE.equals(p.path("roleCode").asText("")) && postActive(p)) {
                    nurse = true;
                    break;
                }
            }
            if (nurse) {
                JsonNode et = emp.path("empType");
                Integer empType = et.isMissingNode() || et.isNull() ? null : et.asInt();
                out.add(new NurseRef(emp.path("id").asLong(0), emp.path("empName").asText(""), empType, true));
                existingNames.add(emp.path("empName").asText(""));
            }
        }
        return out;
    }

    /** 部分更新档案类型为护士(2)，posts 不传=岗位原样保留。 */
    private CallResult patchEmpType(String token, Long empId) {
        ObjectNode body = mapper.createObjectNode();
        body.put("id", empId);
        body.put("empType", 2);
        return http.post("/system/employee/employeeUpsert", token, body.toString());
    }

    /** 岗位有效：未失效（失效日期为空或不早于今天）。 */
    private boolean postActive(JsonNode post) {
        String exp = post.path("expireDate").asText("");
        if (exp.isBlank()) {
            return true;
        }
        try {
            return !LocalDate.parse(exp).isBefore(LocalDate.now());
        } catch (Exception e) {
            return true;
        }
    }

    // ───────────────────────── 造人 ─────────────────────────

    /**
     * 建护士档案 + 护士岗位，走 /system/employee/employeeUpsert。
     *
     * <p>排班选员只认岗位角色（staff_type=2），不依赖登录账号；这里纯建档、不建 sys_user，
     * empType 直接落 2（护士），避免 userUpsert 不带员工类型导致档案被标成医生。
     */
    private CallResult createNurse(String token, long deptId, String name) {
        ObjectNode body = mapper.createObjectNode();
        body.put("empName", name);
        body.put("empType", 2);
        body.put("gender", ThreadLocalRandom.current().nextInt(10) < 8 ? 2 : 1);
        body.put("title", TITLES[ThreadLocalRandom.current().nextInt(TITLES.length)]);
        body.put("position", POSITION_NURSE);
        body.put("phone", nextPhone());
        body.put("education", EDUCATION_COLLEGE);
        ArrayNode posts = body.putArray("posts");
        ObjectNode post = posts.addObject();
        post.put("roleCode", ROLE_NURSE);
        post.put("deptId", deptId);
        post.put("isPrimary", 1);
        return http.post("/system/employee/employeeUpsert", token, body.toString());
    }

    /** 生成一个不与现有重名的姓名；组合撞名时名后拼序号兜底。 */
    private String nextName(Set<String> existingNames) {
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        for (int attempt = 0; attempt < 40; attempt++) {
            String surname = SURNAMES[rnd.nextInt(SURNAMES.length)];
            String given = GIVEN_NAMES[rnd.nextInt(GIVEN_NAMES.length)];
            String name = surname + given;
            if (!existingNames.contains(name)) {
                return name;
            }
        }
        // 兜底：池内组合基本用尽，加序号区分
        String surname = SURNAMES[rnd.nextInt(SURNAMES.length)];
        String given = GIVEN_NAMES[rnd.nextInt(GIVEN_NAMES.length)];
        int suffix = 2;
        String name = surname + given + suffix;
        while (existingNames.contains(name)) {
            suffix++;
            name = surname + given + suffix;
        }
        return name;
    }

    private String nextPhone() {
        String prefix = PHONE_PREFIX[ThreadLocalRandom.current().nextInt(PHONE_PREFIX.length)];
        StringBuilder sb = new StringBuilder(prefix);
        for (int i = 0; i < 8; i++) {
            sb.append(ThreadLocalRandom.current().nextInt(10));
        }
        return sb.toString();
    }

    private Map<String, Object> result(int code, String message) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", code);
        if (message != null) {
            out.put("message", message);
        }
        return out;
    }

    private void requireOk(CallResult r, String action) {
        if (!r.transportOk()) {
            throw new IllegalStateException(action + " 失败：HTTP " + r.httpStatus() + " " + r.message());
        }
        if (r.bizCode() != 200) {
            throw new IllegalStateException(action + " 失败：code=" + r.bizCode() + " " + r.message());
        }
    }

    private record WardGroup(String deptName, int wards) {
    }

    private record NurseRef(Long id, String name, Integer empType, boolean nurse) {
    }
}
