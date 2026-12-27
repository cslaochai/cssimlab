package com.cs.simlab.biz.journey;

import com.cs.simlab.common.util.SimRand;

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

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 病区护理排班仿真：护士长铺班 → 科护士长审核发布 → 护理部备案。
 *
 * <p>为什么不是一条脚本把全院写完：真实排班的每一步都是不同岗位的账号在操作，
 * HIS 也按岗位收口（提交人不能自己审核）。仿真要模拟的是「一群人在用 HIS」，
 * 所以这里按科室登录本科室护士长，按片区登录科护士长，最后护理部主任备案，
 * 三级链各拿各的 token，写进去的留痕才是真的（谁提交、谁审核、谁备案）。
 *
 * <p>排班规则照 HIS 后端校验做：
 * 岗后最短休息 16 小时、周工时 48 小时、连续夜班不超过 2 天、只用病区班次册（use_scope=2）。
 * 排不满记 gap，不硬凑——凑出来的班会以「连续夜班 3 天」这类错误被后端整批拒掉。
 *
 * <p>幂等：只填空缺格。某病区本周已经发布过，再跑一次不会覆盖，也不会重复提交。
 */
public final class NurseRosterService {

    private static final Logger log = LoggerFactory.getLogger(NurseRosterService.class);

    /** 岗位角色码：护士长、护理部主任。 */
    private static final String ROLE_HEAD_NURSE = "10021";
    private static final String ROLE_DIRECTOR = "10039";
    /** 护理调配员：data_scope=1 全院，护士长账号缺失的科室用它兜底铺班。 */
    private static final String ROLE_DISPATCHER = "10044";

    /** 护理排班单元类型（与后端 NurseScheduleUnitTypeEnum 对齐）：1-病区 2-门诊科室。 */
    private static final int UNIT_WARD = 1;
    private static final int UNIT_CLINIC = 2;

    /** HIS 后端硬规则：岗后休息 16 小时、连排夜班上限 2。周工时后端仅告警不拦。 */
    private static final int MIN_REST_MINUTES = 16 * 60;
    private static final int MAX_NIGHT_STREAK = 2;

    private final BizSimProperties props;
    private final JsonHttp http;
    private final AuthClient auth;
    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * HIS 库只读人员目录：配置里的 {@code head-nurses} 是科室 → 账号的快照，
     * 有人调科室、护士长换人时不会自己变。配置里没有的科室按 10021 + dept_id 问它要人，
     * 库不可用（没配 his-db）时为 null，退回「配置账号 → 护理调配员兜底」的老路径。
     */
    private final HisDbDirectory directory;

    /** 账号 → 已切好岗位的会话。56 个账号各登录一次，别每个病区重新登。 */
    private final Map<String, RoleSession> sessions = new HashMap<>();
    /** 科室 → 上级科室，查审核人时上溯用。 */
    private final Map<Long, Long> parentOf = new HashMap<>();

    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile String phase = "idle";
    private volatile int wardsDone;
    private volatile int wardsTotal;
    private volatile Map<String, Object> lastRun = new LinkedHashMap<>();

    public NurseRosterService(BizSimProperties props, JsonHttp http) {
        this(props, http, HisDbDirectory.from(props));
    }

    public NurseRosterService(BizSimProperties props, JsonHttp http, HisDbDirectory directory) {
        this.props = props;
        this.http = http;
        this.auth = new AuthClient(http);
        this.directory = directory;
    }

    // ───────────────────────── 对外入口 ─────────────────────────

    /** 后台跑：HTTP 触发不能等 5 分钟，起一条虚拟线程，进度走 status()。 */
    public Map<String, Object> runAsync(Long wardId, Long deptId, int weeks, boolean audit, boolean file) {
        if (!props.getNurseRoster().isEnabled()) {
            return Map.of("code", 400, "message", "nurse-roster.enabled=false，未开启护理排班仿真");
        }
        if (!running.compareAndSet(false, true)) {
            Map<String, Object> busy = new LinkedHashMap<>();
            busy.put("code", 409);
            busy.put("message", "上一次铺班还没跑完（" + phase + " " + wardsDone + "/" + wardsTotal + "）");
            return busy;
        }
        Thread.ofVirtual().name("nurse-roster").start(() -> {
            try {
                run(wardId, deptId, weeks, audit, file);
            } catch (Exception e) {
                log.warn("护理排班仿真中断：{}", e.getMessage(), e);
                lastRun = result(500, e.getMessage());
            } finally {
                running.set(false);
                phase = "idle";
            }
        });
        Map<String, Object> started = new LinkedHashMap<>();
        started.put("code", 200);
        started.put("message", "已开始铺班，进度看 /api/sim/nurse-roster/status");
        return started;
    }

    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("running", running.get());
        out.put("phase", phase);
        out.put("wardsDone", wardsDone);
        out.put("wardsTotal", wardsTotal);
        out.put("headNurseDepts", props.getNurseRoster().getHeadNurses().size());
        out.put("auditorDepts", props.getNurseRoster().getAuditors().size());
        out.put("director", props.getNurseRoster().getDirector());
        out.put("lastRun", lastRun);
        return out;
    }

    /** 同步跑（自动档与内部调用用），返回每个病区的结果。 */
    public Map<String, Object> run(Long wardId, Long deptId, int weeks, boolean audit, boolean file) {
        return run(wardId, deptId, weeks, audit, file, false);
    }

    /**
     * @param clinicOnly true 时只铺门诊单元（unitType=2），不碰病区夜班：门诊仿真按「今天哪些科室出诊」
     *                   逐个补门诊周表，病区排班是另一套人力模型，顺手重排会打乱夜班连续性
     */
    public Map<String, Object> run(Long wardId, Long deptId, int weeks, boolean audit, boolean file,
                                   boolean clinicOnly) {
        long t0 = System.currentTimeMillis();
        int weekCount = weeks <= 0 ? props.getNurseRoster().getWeeks() : weeks;
        Map<String, Object> renew = props.getNurseRoster().isRenewPost()
                ? renewExpiringPosts(weekCount, deptId)
                : Map.of("skipped", "renew-post 已关");
        List<Unit> units = new ArrayList<>(clinicOnly ? List.of() : loadWards(deptId, wardId));
        if (props.getNurseRoster().isClinicEnabled()) {
            units.addAll(loadClinicUnits(deptId));
        }
        // 本周内调岗交接的人不排：他已经转到别的科室，硬排会被后端按「跨单元支援」整批拒
        Set<Long> departed = new LinkedHashSet<>();
        if (renew.get("departed") instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Number n) {
                    departed.add(n.longValue());
                }
            }
        }
        Map<Long, List<Long>> nursePlan = distribute(units, departed);
        List<Map<String, Object>> results = new ArrayList<>();
        wardsTotal = units.size();
        wardsDone = 0;
        phase = "load-units";
        log.info("护理排班仿真开始：{} 个单元（病区 {} / 门诊 {}）× {} 周，岗位续期 {}",
                units.size(), units.stream().filter(u -> !u.clinic()).count(),
                units.stream().filter(Unit::clinic).count(), weekCount, renew);
        for (Unit unit : units) {
            phase = "unit " + unit.name();
            List<Long> allowed = nursePlan.get(unit.id());
            if (allowed == null || allowed.isEmpty()) {
                Map<String, Object> skip = new LinkedHashMap<>();
                skip.put("unitId", String.valueOf(unit.id()));
                skip.put("unitName", unit.name());
                skip.put("unitType", unit.unitType());
                skip.put("status", "skipped");
                skip.put("message", unit.clinic() ? "本科室没有可排的护理人员"
                        : "本科室护理人力不够覆盖这个病区（每病区至少 2 人才能排夜班）");
                results.add(skip);
                wardsDone++;
                continue;
            }
            try {
                results.add(runUnit(unit, weekCount, audit, file, allowed));
            } catch (Exception e) {
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("unitId", String.valueOf(unit.id()));
                err.put("unitName", unit.name());
                err.put("unitType", unit.unitType());
                err.put("status", "error");
                err.put("message", e.getMessage());
                results.add(err);
                log.warn("单元 {} 铺班失败：{}", unit.name(), e.getMessage());
            }
            wardsDone++;
        }
        Map<String, Object> summary = result(200, null);
        summary.put("wards", units.size());
        summary.put("weeksPerWard", weekCount);
        summary.put("elapsedMs", System.currentTimeMillis() - t0);
        summary.put("postRenew", renew);
        summary.put("details", results);
        lastRun = summary;
        log.info("护理排班仿真完成：{} 个单元，耗时 {} ms", units.size(), System.currentTimeMillis() - t0);
        return summary;
    }

    /** 护理岗位角色码：护士 / 护士长 / 护理部主任 / 科护士长 / 手术室护士 / 调配员 / 分诊 / 门诊输液 / 门诊治疗室。 */
    private static final Set<String> NURSE_ROLE_CODES = Set.of(
            "10014", "10021", "10039", "10040", "10042", "10044", "10054", "10020", "10056", "10057");

    /**
     * 把「本轮要用、但岗位快到期」的护理岗位续期。
     *
     * <p>后端按人跨日校验岗位归属：一条 {@code expire_date} 落在本周中间，这个人从那天起就不算本病区的人，
     * 排班请求会被整批拒（理由是「跨单元支援请先登记借调单」），病区当天直接没人。
     * 真医院这时走的是续聘/借调手续，仿真里就直接把到期岗位续两年。
     *
     * <p>回写走 {@code POST /system/employee/postsUpsert}，语义是<b>整体替换该员工的岗位</b>，
     * 所以必须把原有岗位全量带上、只改目标那条的 expire_date，少带一条等于把人家的岗位删了。
     */
    /** 本条岗位到期后，同一角色是否已经有另一条岗位接着生效（调岗交接）。 */
    private boolean isHandover(JsonNode post, JsonNode empPosts) {
        String role = post.path("roleCode").asText("");
        String exp = post.path("expireDate").asText("");
        if (exp.isBlank()) {
            return false;
        }
        LocalDate expire = LocalDate.parse(exp);
        long deptId = post.path("deptId").asLong(0);
        for (JsonNode q : empPosts) {
            if (q.path("deptId").asLong(0) == deptId || !q.path("roleCode").asText("").equals(role)) {
                continue;
            }
            String qEff = q.path("effectiveDate").asText("");
            if (!qEff.isBlank() && LocalDate.parse(qEff).isAfter(expire)) {
                return true;
            }
        }
        return false;
    }

    private Map<String, Object> renewExpiringPosts(int weeks, Long onlyDeptId) {
        Map<String, Object> out = new LinkedHashMap<>();
        Set<Long> departed = new LinkedHashSet<>();
        LocalDate today = LocalDate.now();
        LocalDate horizon = today.plusDays(7L * Math.max(1, weeks) + 7);
        LocalDate target = today.plusYears(2);
        int renewed = 0;
        int employees = 0;
        int failed = 0;
        try {
            RoleSession base = session("10044", props.getNurseRoster().getDispatcher(), 0);
            for (String key : props.getNurseRoster().getHeadNurses().keySet()) {
                long deptId;
                try {
                    deptId = Long.parseLong(key);
                } catch (NumberFormatException e) {
                    continue;
                }
                if (onlyDeptId != null && onlyDeptId > 0 && onlyDeptId != deptId) {
                    continue;
                }
                CallResult list = http.get(
                        "/system/employee/listPage?deptId=" + deptId + "&pageNum=1&pageSize=200", base.token());
                if (list.bizCode() != 200) {
                    failed++;
                    log.warn("岗位续期：查科室 {} 员工失败 {}", deptId, list.message());
                    continue;
                }
                for (JsonNode emp : list.data().path("records")) {
                    JsonNode empPosts = emp.path("posts");
                    if (!empPosts.isArray() || empPosts.isEmpty()) {
                        continue;
                    }
                    // 先看是不是「调岗交接」：同一角色在本条到期日之后已经有另一条岗位生效（借调期满回原科室、
                    // 合同到期换科室都长这样）。这种不能续——续了等于一个人同时在两个科室执业，后端直接拒。
                    int due = 0;
                    int handover = 0;
                    for (JsonNode p : empPosts) {
                        String exp = p.path("expireDate").asText("");
                        if (exp.isBlank() || !NURSE_ROLE_CODES.contains(p.path("roleCode").asText(""))
                                || LocalDate.parse(exp).isAfter(horizon)) {
                            continue;
                        }
                        if (isHandover(p, empPosts)) {
                            handover++;
                        } else {
                            due++;
                        }
                    }
                    if (handover > 0) {
                        departed.add(emp.path("id").asLong(0));
                        log.info("岗位交接：{}（科室 {}）{} 条岗位到期后已转到别的科室，不续、本周不排",
                                emp.path("empName").asText(""), deptId, handover);
                    }
                    if (due == 0) {
                        continue;
                    }
                    ArrayNode posts = mapper.createArrayNode();
                    for (JsonNode p : empPosts) {
                        ObjectNode one = posts.addObject();
                        String roleCode = p.path("roleCode").asText("");
                        one.put("roleCode", roleCode);
                        one.put("deptId", p.path("deptId").asLong(0));
                        one.put("isPrimary", p.path("isPrimary").asInt(0));
                        String eff = p.path("effectiveDate").asText("");
                        if (!eff.isBlank()) {
                            one.put("effectiveDate", eff);
                        }
                        String exp = p.path("expireDate").asText("");
                        if (!exp.isBlank()) {
                            LocalDate e = LocalDate.parse(exp);
                            // 只续「到期后没有接班岗位」的那条；交接型的保持原样，免得两条有效期叠在一起
                            boolean expired = NURSE_ROLE_CODES.contains(roleCode) && !e.isAfter(horizon)
                                    && !isHandover(p, empPosts);
                            one.put("expireDate", expired ? target.toString() : exp);
                        }
                    }
                    ObjectNode payload = mapper.createObjectNode();
                    payload.put("id", emp.path("id").asText(""));
                    payload.set("posts", posts);
                    CallResult w = http.post("/system/employee/postsUpsert", base.token(), payload.toString());
                    if (w.bizCode() == 200) {
                        employees++;
                        renewed += due;
                        log.info("岗位续期：{}（科室 {}）{} 条护理岗位续到 {}",
                                emp.path("empName").asText(""), deptId, due, target);
                    } else {
                        failed++;
                        log.warn("岗位续期失败：{}（科室 {}）{}",
                                emp.path("empName").asText(""), deptId, w.message());
                    }
                }
            }
        } catch (Exception e) {
            failed++;
            log.warn("岗位续期中断：{}", e.getMessage());
            out.put("error", e.getMessage());
        }
        out.put("renewedPosts", renewed);
        out.put("renewedEmployees", employees);
        out.put("failed", failed);
        out.put("horizon", horizon.toString());
        out.put("departed", new ArrayList<>(departed));
        return out;
    }

    /**
     * 同科室多病区拆分护理人力。     *
     * <p>HIS 的护士只挂到科室（sys_employee_post.dept_id），一个科室三个病区时，
     * 三个病区的周矩阵都会返回同一批护士。若真按每个病区都排全部人，
     * 第二、三个病区必然撞 biz_schedule 唯一键（employee_id + schedule_date + shift_id），
     * 表现为「写 0 行、后端说没有草稿」——第一版就踩了这个坑。
     *
     * <p>按在院患者数分：主病区（满床那个）拿「总人力 − 每个分病区 2 人」，
     * 分病区各留 2 人（刚好够前夜 + 后夜）。总人力不够每区 2 人时，只排得下的病区，
     * 其余记「人力不够」跳过，不硬排。
     */
    private Map<Long, List<Long>> distribute(List<Unit> units, Set<Long> departed) {
        Map<Long, List<Unit>> byDept = new LinkedHashMap<>();
        Map<Long, List<Unit>> clinic = new LinkedHashMap<>();
        for (Unit u : units) {
            if (u.clinic()) {
                clinic.computeIfAbsent(u.deptId(), k -> new ArrayList<>()).add(u);
            } else {
                byDept.computeIfAbsent(u.deptId(), k -> new ArrayList<>()).add(u);
            }
        }
        Map<Long, List<Long>> out = new LinkedHashMap<>();
        LocalDate firstWeek = LocalDate.now().with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));

        // 门诊科室：一人一单元，本科室护理池整体下放，不做多病区拆分。
        for (Map.Entry<Long, List<Unit>> e : clinic.entrySet()) {
            for (Unit u : e.getValue()) {
                RoleSession head = rosterSession(u);
                Matrix m = loadMatrix(head, u, firstWeek, null);
                Set<Long> poolSet = new LinkedHashSet<>();
                for (Nurse n : m.nurses()) {
                    if (departed != null && departed.contains(n.id())) {
                        continue;
                    }
                    poolSet.add(n.id());
                }
                out.put(u.id(), new ArrayList<>(poolSet));
            }
        }

        // 病区：同科室多病区按在院患者数拆分护理人力。
        for (Map.Entry<Long, List<Unit>> e : byDept.entrySet()) {
            List<Unit> group = new ArrayList<>(e.getValue());
            group.sort(Comparator.comparingInt(Unit::occupiedBeds).reversed());
            RoleSession head = rosterSession(group.get(0));
            Matrix m = loadMatrix(head, group.get(0), firstWeek, null);
            Set<Long> poolSet = new LinkedHashSet<>();
            for (Nurse n : m.nurses()) {
                if (departed != null && departed.contains(n.id())) {
                    continue;
                }
                poolSet.add(n.id());
            }
            List<Long> pool = new ArrayList<>(poolSet);
            if (group.size() == 1) {
                out.put(group.get(0).id(), pool);
                continue;
            }
            int n = group.size();
            int minBranch = 2; // 每病区保底 2 人，够前夜/后夜轮换
            if (pool.size() <= minBranch * n) {
                // 人不够铺满每个病区：只保住能排夜班的那些，剩下的记空
                int capacity = Math.max(1, pool.size() / minBranch);
                for (int i = 0; i < n; i++) {
                    if (i < capacity) {
                        out.put(group.get(i).id(), new ArrayList<>(pool.subList(i * minBranch, Math.min(pool.size(), (i + 1) * minBranch))));
                    }
                }
                continue;
            }
            // 按各病区在院患者数占比分摊护理人力：先留保底夜班，剩余按工作量比例切；
            // 在院全空时均分。责任护士分管床位数有上限，人随患者走，不把人力都压到主病区。
            int[] alloc = new int[n];
            for (int i = 0; i < n; i++) {
                alloc[i] = minBranch;
            }
            int remainder = pool.size() - minBranch * n;
            int totalOcc = group.stream().mapToInt(Unit::occupiedBeds).sum();
            if (totalOcc > 0) {
                double[] raw = new double[n];
                int floorSum = 0;
                for (int i = 0; i < n; i++) {
                    raw[i] = remainder * (double) group.get(i).occupiedBeds() / totalOcc;
                    alloc[i] += (int) Math.floor(raw[i]);
                    floorSum += (int) Math.floor(raw[i]);
                }
                int left = remainder - floorSum;
                // 最大余数法：小数部分大者先补 1，把零头分完
                Integer[] order = new Integer[n];
                for (int i = 0; i < n; i++) {
                    order[i] = i;
                }
                java.util.Arrays.sort(order, (a, b) -> Double.compare(raw[b] - Math.floor(raw[b]), raw[a] - Math.floor(raw[a])));
                for (int k = 0; k < left; k++) {
                    alloc[order[k]] += 1;
                }
            } else {
                int base = remainder / n;
                for (int i = 0; i < n; i++) {
                    alloc[i] += base;
                }
                for (int k = 0; k < remainder % n; k++) {
                    alloc[k] += 1;
                }
            }
            int cursor = 0;
            for (int i = 0; i < n; i++) {
                int end = Math.min(pool.size(), cursor + alloc[i]);
                out.put(group.get(i).id(), new ArrayList<>(pool.subList(cursor, end)));
                cursor = end;
            }
        }
        return out;
    }

    // ───────────────────────── 病区清单 ─────────────────────────

    private List<Unit> loadWards(Long deptId, Long wardId) {
        RoleSession admin = admin();
        StringBuilder path = new StringBuilder("/system/ward/selectList");
        if (deptId != null) {
            path.append("?deptId=").append(deptId);
        }
        CallResult r = http.get(path.toString(), admin.token());
        requireOk(r, "取病区清单");
        Map<String, String> headNurses = props.getNurseRoster().getHeadNurses();
        List<Long> onlyDepts = props.getNurseRoster().getDeptIds();
        List<Unit> out = new ArrayList<>();
        for (JsonNode n : r.data()) {
            long id = n.path("wardId").asLong(0);
            long dept = n.path("deptId").asLong(0);
            String name = n.path("wardName").asText("");
            if (id <= 0 || dept <= 0) {
                continue;
            }
            if (wardId != null && wardId != id) {
                continue;
            }
            if (!onlyDepts.isEmpty() && !onlyDepts.contains(dept)) {
                continue;
            }
            // 没有本科室护士长账号不跳过：rosterSession 会降级护理调配员(10044，全院数据范围)兜底铺班，
            // 不存在「拿别科护士长顶、被跨科校验拒」的问题；护士池为空的病区在选员阶段自然排不出班。
            out.add(new Unit(id, name, dept, UNIT_WARD, n.path("occupiedBeds").asInt(0)));
        }
        int max = props.getNurseRoster().getMaxWards();
        if (max > 0 && out.size() > max) {
            return out.subList(0, max);
        }
        return out;
    }

    // ───────────────────────── 门诊科室清单（unitType=2）─────────────────────────

    /**
     * 门诊护理科室：清单来自配置 {@code clinicDeptIds}。科室名逐个调 /system/department/getById 取；
     * 配置为空则不枚举任何门诊科室，避免把没配护理岗的行政科室也排进来。
     */
    private List<Unit> loadClinicUnits(Long deptId) {
        List<Long> deptIds = new ArrayList<>(props.getNurseRoster().getClinicDeptIds());
        if (deptId != null) {
            deptIds.removeIf(d -> d.longValue() != deptId.longValue());
            // 显式点名一个科室时，不再要求它出现在 clinic-dept-ids 清单里。
            // 门诊仿真按「今天哪些科室出诊」逐个铺周表，出诊科室是 HIS 排班给的、会天天变；
            // 配置清单跟不上时，表现就是大批科室有医生排班、门诊护理排班一片空白，分诊只能靠配置兜底。
            if (deptId > 0 && !deptIds.contains(deptId)) {
                deptIds.add(deptId);
            }
        }
        List<Unit> out = new ArrayList<>();
        if (deptIds.isEmpty()) {
            return out;
        }
        RoleSession admin = admin();
        for (Long dept : deptIds) {
            String name = deptName(admin, dept);
            if (name == null || name.isBlank()) {
                continue;
            }
            out.add(new Unit(dept, name, dept, UNIT_CLINIC, 0));
        }
        return out;
    }

    private String deptName(RoleSession admin, Long deptId) {
        CallResult r = http.get("/system/department/getById?deptId=" + deptId, admin.token());
        if (r.bizCode() == 200 && r.data().path("deptName").asText(null) != null) {
            return r.data().path("deptName").asText("");
        }
        return null;
    }

    // ───────────────────────── 单个病区 ─────────────────────────

    /** 铺班会话：有本科室护士长用护士长；护士长岗失效/缺失时降级护理调配员(10044，全院数据范围)兜底，单个科室不可用不阻塞整轮。 */
    private RoleSession rosterSession(Unit u) {
        long deptId = u.deptId();
        String head = props.getNurseRoster().getHeadNurses().get(String.valueOf(deptId));
        // 配置是人事快照：人调岗/换科室后快照会指到不持护士长岗的账号；库在读得通时先核对，不符就弃用配置、按目录重取
        if (head != null && !head.isBlank() && directory != null && directory.available()
                && !directory.accountInDeptRole(head, ROLE_HEAD_NURSE, deptId)) {
            log.warn("科室 {} 配置护士长 {} 不在岗/岗位不符，按 HIS 库重取", deptId, head);
            head = null;
        }
        if (head == null || head.isBlank()) {
            // 配置里没有这个科室：按 10021 + dept_id 问 HIS 库要一位在岗护士长（库里也没有就不硬顶）
            head = directory == null ? null : directory.findUsername(ROLE_HEAD_NURSE, deptId, null);
            if (head != null && !head.isBlank()) {
                log.info("科室 {} 配置里没有护士长账号，按 HIS 库取到 {}", deptId, head);
            }
        }
        if (head != null) {
            try {
                return session(ROLE_HEAD_NURSE, head, deptId);
            } catch (Exception e) {
                log.warn("科室 {} 护士长 {} 岗位不可用（{}），降级护理调配员兜底", deptId, head, e.getMessage());
            }
        }
        return session(ROLE_DISPATCHER, props.getNurseRoster().getDispatcher(), 0);
    }

    private Map<String, Object> runUnit(Unit unit, int weeks, boolean audit, boolean file, List<Long> allowed) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("unitId", String.valueOf(unit.id()));
        out.put("unitName", unit.name());
        out.put("unitType", unit.unitType());
        out.put("nursePool", allowed.size());

        RoleSession head = rosterSession(unit);
        List<Map<String, Object>> weekResults = new ArrayList<>();
        LocalDate weekStart = LocalDate.now().with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        Map<Long, Seed> carry = null;

        for (int i = 0; i < weeks; i++) {
            LocalDate start = weekStart.plusWeeks(i);
            Map<String, Object> week = new LinkedHashMap<>();
            week.put("weekStart", start.toString());
            weekResults.add(week);
            try {
                Matrix m = loadMatrix(head, unit, start, allowed);
                week.put("nurses", m.nurses().size());
                week.put("shifts", m.shifts().size());
                PublishSummary pub = m.publish();
                if (carry == null) {
                    // 本周的上一周是本轮第一周时，先把上周最后一班读回来，别让周一撞「连排夜班 / 岗后 16h」
                    carry = seedsOf(loadMatrix(head, unit, start.minusWeeks(1), allowed), start);
                }
                Plan plan = solve(m, unit, start, carry);
                carry = plan.tail();
                // 定额已被已发布班占满（没新排班、也没有缺口）才跳过；已发布但缺额的周只补空格，不覆盖已有班。
                boolean alreadyFull = plan.assigned() == 0 && plan.gaps().isEmpty();
                if (alreadyFull && pub.draft() == 0 && pub.pending() == 0) {
                    week.put("status", "本周已满编（" + pub.published() + " 行生效），未改动");
                    continue;
                }
                week.put("planned", plan.assigned());
                week.put("gaps", plan.gaps());
                WriteResult wr = write(head, unit, start, plan);
                week.put("written", wr.written());
                if (wr.failed() > 0) {
                    week.put("batchError", wr.firstError());
                }
                week.put("submit", submitWeek(head, unit, start));
                if (audit) {
                    week.put("audit", auditWeek(unit, start));
                }
                if (file) {
                    week.put("file", fileWeek(unit, start));
                }
            } catch (Exception e) {
                week.put("status", "error");
                week.put("message", e.getMessage());
                log.warn("单元 {} 周 {} 铺班失败：{}", unit.name(), start, e.getMessage());
            }
        }
        out.put("weeks", weekResults);
        return out;
    }

    /** allowed 非空时只取这批护士：同科室多病区各排各的子集，不抢同一批人。 */
    private Matrix loadMatrix(RoleSession head, Unit unit, LocalDate weekStart, List<Long> allowed) {
        ObjectNode body = mapper.createObjectNode();
        body.put("unitType", unit.unitType());
        body.put("wardId", unit.id());
        body.put("weekStart", weekStart.toString());
        CallResult r = http.post("/nursing/schedule/weekMatrix", head.token(), body.toString());
        requireOk(r, "读取周矩阵");
        JsonNode data = r.data();
        List<Nurse> nurses = new ArrayList<>();
        for (JsonNode n : data.path("nurses")) {
            long id = n.path("employeeId").asLong(0);
            // 病区夜班仍锁切片（一人只落一个病区）；日班允许回退全科室池补员，切片外闲人标注 inSlice=false 供选员兜底。
            boolean inSlice = allowed == null || allowed.contains(id);
            nurses.add(new Nurse(id, n.path("nurseName").asText(""), inSlice));
        }
        List<Shift> shifts = new ArrayList<>();
        for (JsonNode n : data.path("shifts")) {
            shifts.add(new Shift(
                    n.path("shiftId").asLong(0),
                    n.path("shiftName").asText(""),
                    parseTime(n.path("startTime").asText("08:00")),
                    parseTime(n.path("endTime").asText("16:00")),
                    n.path("durationMinutes").asInt(480),
                    n.path("night").asBoolean(false)));
        }
        Set<String> occupied = new LinkedHashSet<>();
        List<Cell> cells = new ArrayList<>();
        for (JsonNode c : data.path("cells")) {
            int status = c.path("scheduleStatus").asInt(0);
            // 只把「已排上班」的格记为占用：旧班把人排成休息的格不占人，补位时可把这位护士排上班。
            // 休息格仍进 cells 供基线避让（工时/连击），只是不挡选员。
            if (status == 1) {
                occupied.add(c.path("employeeId").asText("") + "|" + c.path("scheduleDate").asText(""));
            }
            String ds = c.path("scheduleDate").asText("");
            if (ds.length() < 10) {
                continue;
            }
            cells.add(new Cell(c.path("employeeId").asLong(0), LocalDate.parse(ds.substring(0, 10)),
                    c.path("shiftId").asLong(0), status));
        }
        JsonNode sum = data.path("publishSummary");
        PublishSummary publish = new PublishSummary(
                sum.path("draft").asInt(0), sum.path("pending").asInt(0),
                sum.path("published").asInt(0), sum.path("total").asInt(0));
        return new Matrix(nurses, shifts, occupied, publish, cells);
    }

    // ───────────────────────── 求解 ─────────────────────────

    /**
     * 贪心：先定夜班再定白班，每人每天最多一班。
     *
     * <p>选人顺序按「本周累计工时少的先上」——这跟护士长的实际考虑一致，也天然抑制
     * 「同一个人连排六天」；排不上写休，不为了凑人数突破后端规则。
     */
    private Plan solve(Matrix m, Unit unit, LocalDate weekStart, Map<Long, Seed> seeds) {
        // 本周库中已排的上班格先作基线：休息间隔、周工时、夜班连击都基于真实已有班避让，
        // 否则重排时看不到本周已有相邻日班，可能给刚上完班的人再接一班，被后端 overlap 整批拒。
        Map<Long, Baseline> baseline = baselineOf(m);
        Map<Long, NurseState> states = new LinkedHashMap<>();
        for (Nurse n : m.nurses()) {
            NurseState st = new NurseState(n);
            Baseline b = baseline.get(n.id());
            Seed seed = seeds == null ? null : seeds.get(n.id());
            if (b != null) {
                // 本周已有班只贡献工时/已排天数；末班时刻与连击不取本周（含排在后面的未来班），否则周一会被「未来班」误判休息不足。
                st.weekMinutes = b.weekMinutes();
                st.assignedDays = b.assignedDays();
                if (b.existing() != null) {
                    st.existingByDate.putAll(b.existing());
                }
            }
            if (seed != null) {
                st.lastEnd = seed.lastEnd();
                st.lastNightDate = seed.lastNightDate();
                st.nightStreak = seed.nightStreak();
                st.lastShiftNight = seed.lastNightDate() != null;
            } else if (b != null) {
                st.lastEnd = b.lastEnd();
                st.lastNightDate = b.lastNightDate();
                st.nightStreak = b.nightStreak();
                st.lastShiftNight = b.lastNightDate() != null;
            }
            states.put(n.id(), st);
        }
        enrichFromDb(states, m, weekStart);
        for (String key : m.occupied()) {
            int bar = key.indexOf('|');
            long eid = Long.parseLong(key.substring(0, bar));
            NurseState st = states.get(eid);
            if (st != null) {
                st.workedDays.add(LocalDate.parse(key.substring(bar + 1)));
            }
        }
        // 已有在岗按「日|班次」归组：补员只补到定额为止，已满的班次不再叠加人，避免多轮跑批把夜班滚成超编。
        Map<String, Set<Long>> onDutyByShift = new LinkedHashMap<>();
        for (Cell c : m.cells()) {
            if (c.status() != 1) {
                continue;
            }
            onDutyByShift.computeIfAbsent(c.date() + "|" + c.shiftId(), k -> new LinkedHashSet<>())
                    .add(c.employeeId());
        }
        List<Shift> ordered = new ArrayList<>(m.shifts());
        Map<String, Integer> need = effectivePosts(m, unit);
        // 有配置的班次优先，且夜班先定（夜班缺口最难补）；未配置的班次不排
        ordered.sort(Comparator
                .comparingInt((Shift s) -> need.containsKey(s.name()) ? 0 : 1)
                .thenComparing((Shift s) -> s.night() ? 0 : 1)
                .thenComparing(Comparator.comparingInt(Shift::minutes).reversed()));

        Map<LocalDate, List<Assignment>> byDate = new LinkedHashMap<>();
        List<Map<String, Object>> gaps = new ArrayList<>();
        for (int d = 0; d < 7; d++) {
            LocalDate date = weekStart.plusDays(d);
            List<Assignment> day = new ArrayList<>();
            byDate.put(date, day);
            Set<Long> taken = new LinkedHashSet<>();
            Shift activeNight = activeNightFor(m, need, d);
            for (Shift shift : ordered) {
                int want = need.getOrDefault(shift.name(), 0);
                if (want <= 0) {
                    continue;
                }
                // 两人病区每天只上一个夜班，前夜/后夜按天轮换（今天 00-08、明天 16-23）：
                // 固定只排后夜会「连二休一」，每三天必然整病区少一个人；轮着来每天都能有人接夜。
                // 两人病区的周末只留夜班值班：工作日白班+夜班两个人轮满，周末再排白班就把 48h 用光，
                // 结果周日整病区一个人都不在（病区不可能没人值守）。
                if (!shift.night() && m.nurses().size() <= 2
                        && (date.getDayOfWeek() == DayOfWeek.SATURDAY || date.getDayOfWeek() == DayOfWeek.SUNDAY)) {
                    continue;
                }
                if (shift.night() && activeNight != null && shift.id() != activeNight.id()) {
                    continue;
                }
                // 该班已有在岗人数，只补差额；已满的班次不再叠加，避免多轮跑批超编。
                Set<Long> already = onDutyByShift.getOrDefault(date + "|" + shift.id(), Set.of());
                int slots = want - already.size();
                for (int k = 0; k < slots; k++) {
                    Nurse pick = null;
                    for (NurseState st : states.values()) {
                        if (taken.contains(st.nurse.id()) || already.contains(st.nurse.id())
                                || m.occupied().contains(st.nurse.id() + "|" + date)) {
                            continue;
                        }
                        // 夜班锁切片：一人只落一个病区；日班可回退切片外全池补员。
                        if (shift.night() && !st.nurse.inSlice()) {
                            continue;
                        }
                        if (!canTake(st, shift, date)) {
                            continue;
                        }
                        if (pick == null || better(st, states.get(pick.id()), date)) {
                            pick = st.nurse;
                        }
                    }
                    if (pick == null) {
                        Map<String, Object> gap = new LinkedHashMap<>();
                        gap.put("date", date.toString());
                        gap.put("shift", shift.name());
                        gap.put("missing", slots - k);
                        gaps.add(gap);
                        break;
                    }
                    taken.add(pick.id());
                    day.add(new Assignment(pick, shift));
                    states.get(pick.id()).apply(shift, date);
                }
            }
            // 兜底：病区不能出现「一整天没人」。规则卡死（连排满、工时满）时，挑一个还能动的先顶一班。
            if (day.stream().noneMatch(a -> a.shift() != null)) {
                for (NurseState st : states.values()) {
                    if (m.occupied().contains(st.nurse.id() + "|" + date)) {
                        continue;
                    }
                    Shift rescue = null;
                    for (Shift s : ordered) {
                        if (need.getOrDefault(s.name(), 0) > 0 && canTake(st, s, date)) {
                            rescue = s;
                            break;
                        }
                    }
                    if (rescue == null) {
                        // 定额内的班一个都排不动时，退一步：不挑班次，只要这天还能上就先顶一班
                        for (Shift s : ordered) {
                            if (canTake(st, s, date)) {
                                rescue = s;
                                break;
                            }
                        }
                    }
                    if (rescue != null) {
                        taken.add(st.nurse.id());
                        day.add(new Assignment(st.nurse, rescue));
                        st.apply(rescue, date);
                        break;
                    }
                }
            }
            // 没排上班的人写「休」：排班矩阵里空着和「休」是两回事，空着护士长看不出谁没人管
            for (NurseState st : states.values()) {
                if (!taken.contains(st.nurse.id()) && !m.occupied().contains(st.nurse.id() + "|" + date)) {
                    day.add(new Assignment(st.nurse, null));
                }
            }
        }
        int assigned = byDate.values().stream().mapToInt(l -> (int) l.stream().filter(a -> a.shift() != null).count()).sum();
        Map<Long, Seed> tail = new LinkedHashMap<>();
        for (NurseState st : states.values()) {
            tail.put(st.nurse.id(), new Seed(st.lastEnd, st.lastNightDate, st.nightStreak));
        }
        return new Plan(byDate, gaps, assigned, tail);
    }

    /**
     * 上周尾巴 → 本周初值。后端 {@code batchUpsert} 是「按人跨日」校验连续夜班与岗后休息，
     * 只看本周会把上周日刚上完夜班的人再排到周一，整批被拒（那一整天该病区的格连同「休」一起写不进去），
     * 于是出现「某天整个病区没人」。所以排本周前先读上周矩阵，把每人的最后一班结束时间与夜班连击数带上。
     */
    private Map<Long, Seed> seedsOf(Matrix prev, LocalDate start) {
        Map<Long, Shift> shiftById = new LinkedHashMap<>();
        for (Shift s : prev.shifts()) {
            shiftById.put(s.id(), s);
        }
        Map<Long, Map<LocalDate, Shift>> worked = new LinkedHashMap<>();
        Map<Long, LocalDateTime> lastEnd = new LinkedHashMap<>();
        for (Cell c : prev.cells()) {
            if (c.status() != 1 || !c.date().isBefore(start)) {
                continue;
            }
            Shift sh = shiftById.get(c.shiftId());
            if (sh == null) {
                continue;
            }
            worked.computeIfAbsent(c.employeeId(), k -> new LinkedHashMap<>()).put(c.date(), sh);
            LocalDateTime end = LocalDateTime.of(c.date(), sh.end());
            if (!sh.end().isAfter(sh.start())) {
                end = end.plusDays(1);
            }
            LocalDateTime cur = lastEnd.get(c.employeeId());
            if (cur == null || end.isAfter(cur)) {
                lastEnd.put(c.employeeId(), end);
            }
        }
        Map<Long, Seed> out = new LinkedHashMap<>();
        for (Map.Entry<Long, Map<LocalDate, Shift>> e : worked.entrySet()) {
            Map<LocalDate, Shift> days = e.getValue();
            LocalDate last = days.keySet().stream().max(LocalDate::compareTo).orElse(null);
            LocalDate nightDate = null;
            int streak = 0;
            while (last != null && days.containsKey(last) && days.get(last).night()) {
                if (nightDate == null) {
                    nightDate = last;
                }
                streak++;
                last = last.minusDays(1);
            }
            out.put(e.getKey(), new Seed(lastEnd.get(e.getKey()), nightDate, streak));
        }
        return out;
    }

    /**
     * 本周已有上班格 → 每人避让基线（最后一班结束、夜班连击、累计工时、已排天数）。
     *
     * <p>与 {@link #seedsOf} 的区别：seeds 读的是上周本单元的尾巴，用于本周初的避让；
     * 这里读本周矩阵里已经落库的上班格，重排/补草稿时把这些已有班算进当前状态，
     * 选员才不会在本周已有相邻日班的基础上再排一班。
     */
    private Map<Long, Baseline> baselineOf(Matrix m) {
        Map<Long, Shift> shiftById = new LinkedHashMap<>();
        for (Shift s : m.shifts()) {
            shiftById.put(s.id(), s);
        }
        Map<Long, Map<LocalDate, Shift>> worked = new LinkedHashMap<>();
        for (Cell c : m.cells()) {
            if (c.status() != 1) {
                continue;
            }
            Shift sh = shiftById.get(c.shiftId());
            if (sh == null) {
                continue;
            }
            worked.computeIfAbsent(c.employeeId(), k -> new LinkedHashMap<>()).put(c.date(), sh);
        }
        Map<Long, Baseline> out = new LinkedHashMap<>();
        for (Map.Entry<Long, Map<LocalDate, Shift>> e : worked.entrySet()) {
            int minutes = 0;
            int days = 0;
            // 末班时刻与夜班连击不取本周矩阵（含排在后面的未来班），由 enrichFromDb 按 weekStart
            // 之前的历史班填；这里本周已有班只贡献工时与已排天数，避免未来班把 lastEnd 顶到开工后。
            for (LocalDate d : e.getValue().keySet()) {
                minutes += e.getValue().get(d).minutes();
                days++;
            }
            out.put(e.getKey(), new Baseline(null, null, 0, minutes, days, e.getValue()));
        }
        return out;
    }

    /**
     * 用 his-db 只读回读员工近 14 天跨单元历史班，补齐 seed/baseline 看不到的岗后休息避让、
     * 连夜判定与本周工时。库不可用时原样保留本单元基线，不阻断铺班。
     */
    private void enrichFromDb(Map<Long, NurseState> states, Matrix m, LocalDate weekStart) {
        if (directory == null || !directory.available() || states.isEmpty()) {
            return;
        }
        Map<Long, List<HisDbDirectory.Slot>> hist = directory.recentSlots(
                states.keySet(), weekStart.minusDays(14), weekStart.plusDays(6));
        if (hist.isEmpty()) {
            return;
        }
        for (Map.Entry<Long, NurseState> e : states.entrySet()) {
            List<HisDbDirectory.Slot> slots = hist.get(e.getKey());
            if (slots == null || slots.isEmpty()) {
                continue;
            }
            NurseState st = e.getValue();
            int weekFromDb = 0;
            LocalDate latestNight = null;
            Set<LocalDate> nights = new LinkedHashSet<>();
            LocalDateTime histLastEnd = null;
            boolean histLastNight = false;
            for (HisDbDirectory.Slot s : slots) {
                st.workedDays.add(s.date());
                // 本周班次只计入工时；末班时刻/夜班连击基线一律只取 weekStart 之前的历史班，
                // 否则排在后面的未来班把 lastEnd 顶到开工日之后，周一选班被「未来班」误判休息不足。
                if (!s.date().isBefore(weekStart)) {
                    weekFromDb += s.minutes();
                    continue;
                }
                if (s.night()) {
                    nights.add(s.date());
                    if (latestNight == null || s.date().isAfter(latestNight)) {
                        latestNight = s.date();
                    }
                }
                if (histLastEnd == null || s.endAt().isAfter(histLastEnd)) {
                    histLastEnd = s.endAt();
                    histLastNight = s.night();
                }
            }
            // 末班结束时刻：历史班优先，基线兜底
            LocalDateTime lastEnd = histLastEnd != null ? histLastEnd : st.lastEnd;
            boolean lastNightShift = histLastEnd != null ? histLastNight : st.lastShiftNight;
            if (weekFromDb > st.weekMinutes) {
                st.weekMinutes = weekFromDb;
            }
            LocalDate lastNight = st.lastNightDate;
            int streak = st.nightStreak;
            if (latestNight != null) {
                int s = 0;
                LocalDate cur = latestNight;
                while (nights.contains(cur)) {
                    s++;
                    cur = cur.minusDays(1);
                }
                if (lastNight == null || latestNight.isAfter(lastNight) || s > streak) {
                    lastNight = latestNight;
                    streak = s;
                }
            }
            st.lastEnd = lastEnd;
            st.lastShiftNight = lastNightShift;
            st.lastNightDate = lastNight;
            st.nightStreak = streak;
        }
    }

    /**
     * 两人病区的当日夜班轮换：前夜(16-23)与后夜(00-08)隔天交替。
     *
     * <p>不轮换时只能永远排后夜：白班 08-16 的人第二天 00:00 上后夜不足 16h，后夜的人连排两天又到上限，
     * 于是每三天必有一天排不出夜班 —— 全院 40 多个两人病区同一天一起少人，看着就是假数据。
     * 改成交替后「白班后次日前夜」间隔 24h，夜班这个人连两天换人，每天都有人接夜。
     */
    private Shift activeNightFor(Matrix m, Map<String, Integer> need, int dayIndex) {
        List<Shift> nights = new ArrayList<>();
        for (Shift s : m.shifts()) {
            if (s.night() && need.getOrDefault(s.name(), 0) > 0) {
                nights.add(s);
            }
        }
        if (m.nurses().size() > 2 || nights.size() < 2) {
            return null;
        }
        nights.sort(Comparator.comparingInt(Shift::minutes).reversed());
        long phase = Math.abs((long) m.hashCode() + dayIndex);
        return nights.get((int) (phase % nights.size()));
    }

    /** 配置 Map 的键可能写成 `[护理主班]` 这类带方括号的形式，归一化成后端班次裸名再匹配。 */
    private static Map<String, Integer> stripBracketKeys(Map<String, Integer> raw) {
        Map<String, Integer> out = new LinkedHashMap<>();
        if (raw == null) {
            return out;
        }
        raw.forEach((k, v) -> {
            String key = k == null ? "" : k.replace("[", "").replace("]", "").trim();
            out.put(key, v);
        });
        return out;
    }

    /**
     * 按真实人力缩放每日班次定额。
     *
     * <p>配置的定额是「满编病区」的标准（主 1 / 白 2 / 帮 1 / 前夜 1 / 后夜 1 = 6 人）。
     * 同科室分出来的分病区只有 2 个人，照满编定额去排只会得到一整周的红字缺口，
     * 看着像系统坏了。这里先保夜班各 1 人（夜班不能空），剩下的名额再分给白班类。
     */
    private Map<String, Integer> effectivePosts(Matrix m, Unit unit) {
        // 门诊科室：只排白班类，不设夜班定额。标准定额是满编（主1+白4=5），小科室在编 1~2 人照满编排
        // 只会得到一整周缺口；这里按在编收口：主班仅 pool≥2 留 1，其余名额给白班，当天在岗不超 pool。
        if (unit.clinic()) {
            Map<String, Integer> clinicCfg = stripBracketKeys(props.getNurseRoster().getClinicPosts());
            Map<String, Integer> clinicNeed = new LinkedHashMap<>();
            int pool = m.nurses().size();
            if (pool <= 0) {
                return clinicNeed;
            }
            int stdTotal = clinicCfg.values().stream().mapToInt(Integer::intValue).sum();
            String leadName = clinicCfg.keySet().stream().filter(k -> k.contains("主班")).findFirst().orElse(null);
            String whiteName = clinicCfg.keySet().stream().filter(k -> !k.contains("主班")).findFirst().orElse(null);
            if (pool >= stdTotal) {
                for (Shift s : m.shifts()) {
                    if (s.night()) {
                        continue;
                    }
                    Integer c = clinicCfg.get(s.name());
                    if (c != null && c > 0) {
                        clinicNeed.put(s.name(), c);
                    }
                }
                return clinicNeed;
            }
            int lead = (leadName != null && pool >= 2) ? 1 : 0;
            int white = Math.max(0, pool - lead);
            if (lead > 0) {
                clinicNeed.put(leadName, lead);
            }
            if (white > 0 && whiteName != null) {
                clinicNeed.put(whiteName, white);
            }
            return clinicNeed;
        }
        Map<String, Integer> cfg = stripBracketKeys(props.getNurseRoster().getPosts());
        Map<String, Integer> need = new LinkedHashMap<>();
        int total = 0;
        int nightCount = 0;
        for (Shift s : m.shifts()) {
            Integer c = cfg.get(s.name());
            if (c == null || c <= 0) {
                continue;
            }
            need.put(s.name(), c);
            total += c;
            if (s.night()) {
                nightCount += 1;
            }
        }
        int pool = m.nurses().size();
        if (pool >= total) {
            return need;
        }
        // 夜班名额：两人病区两个夜班都留着（每天只激活一个、按天轮换，见 activeNightFor），
        // 再多的人则按 pool-1 收口，永远留一个位置给白班。
        int nightKeep = pool == 2 ? Math.min(nightCount, 2) : Math.min(nightCount, Math.max(1, pool - 1));
        List<Shift> nights = new ArrayList<>();
        for (Shift s : m.shifts()) {
            if (s.night() && need.containsKey(s.name()) && need.get(s.name()) > 0) {
                nights.add(s);
            }
        }
        nights.sort(Comparator.comparingInt(Shift::minutes).reversed());
        for (int i = 0; i < nights.size(); i++) {
            if (i >= nightKeep) {
                need.put(nights.get(i).name(), 0);
            }
        }
        int remain = pool == 2 ? Math.max(0, pool - 1) : Math.max(0, pool - Math.min(nightKeep, nights.size()));
        for (Shift s : m.shifts()) {
            if (s.night() || !need.containsKey(s.name())) {
                continue;
            }
            int give = Math.min(need.get(s.name()), remain);
            need.put(s.name(), give);
            remain -= give;
        }
        return need;
    }

    /** 同一天不重复、夜班后 16h、连排夜班 ≤2。白班→白班不套岗后休息（与后端 assertRestAfterNight 同口径）。 */
    private boolean canTake(NurseState st, Shift shift, LocalDate date) {
        if (st.workedDays.contains(date)) {
            return false;
        }
        // 避让合并本轮新排/上周历史与本周存量相邻班：末班取时间更晚者；连夜取连击更长者。
        LocalDateTime lastEnd = st.lastEnd;
        boolean lastNight = st.lastShiftNight;
        LocalDate exDate = null;
        Shift ex = null;
        for (Map.Entry<LocalDate, Shift> e : st.existingByDate.entrySet()) {
            if (e.getKey().isBefore(date) && (exDate == null || e.getKey().isAfter(exDate))) {
                exDate = e.getKey();
                ex = e.getValue();
            }
        }
        if (ex != null) {
            LocalDateTime eEnd = shiftEnd(ex, exDate);
            if (lastEnd == null || eEnd.isAfter(lastEnd)) {
                lastEnd = eEnd;
                lastNight = ex.night();
            }
        }
        LocalDateTime start = LocalDateTime.of(date, shift.start());
        if (lastNight && lastEnd != null
                && Duration.between(lastEnd, start).toMinutes() < MIN_REST_MINUTES) {
            return false;
        }
        // 周工时：后端 max_week_hours=48h 仅告警留痕、不拦截保存；这里不硬拒，
        // 均衡交给 better 排序优先工时低者，避免周末白班被自加的 48h 门槛挡死。
        if (shift.night()) {
            int streak = st.nightStreak;
            Shift yesterday = st.existingByDate.get(date.minusDays(1));
            if (yesterday != null && yesterday.night()) {
                streak = Math.max(streak, existingNightStreak(st, date.minusDays(1)));
            }
            if (streak >= MAX_NIGHT_STREAK) {
                return false;
            }
        }
        return true;
    }

    private LocalDateTime shiftEnd(Shift sh, LocalDate date) {
        LocalDateTime end = LocalDateTime.of(date, sh.end());
        if (!sh.end().isAfter(sh.start())) {
            end = end.plusDays(1);
        }
        return end;
    }

    /** 从 from 日往前数存量连续夜班天数。 */
    private int existingNightStreak(NurseState st, LocalDate from) {
        int s = 0;
        LocalDate d = from;
        while (st.existingByDate.containsKey(d) && st.existingByDate.get(d).night()) {
            s++;
            d = d.minusDays(1);
        }
        return s;
    }

    private boolean better(NurseState a, NurseState b, LocalDate date) {
        // 同条件下切片内（本病区归属）优先，切片外闲人只做日班兜底。
        if (a.nurse.inSlice() != b.nurse.inSlice()) {
            return a.nurse.inSlice();
        }
        int ma = a.weekMinutes + a.bias;
        int mb = b.weekMinutes + b.bias;
        if (ma != mb) {
            return ma < mb;
        }
        if (a.assignedDays != b.assignedDays) {
            return a.assignedDays < b.assignedDays;
        }
        // 全部平手时别按名单顺序挑，否则全院几百个病区同一步调
        return SimRand.r().nextBoolean();
    }

    // ───────────────────────── 写入与流转 ─────────────────────────

    private WriteResult write(RoleSession head, Unit unit, LocalDate start, Plan plan) {
        int written = 0;
        int failed = 0;
        String firstError = null;
        for (Map.Entry<LocalDate, List<Assignment>> e : plan.byDate().entrySet()) {
            LocalDate date = e.getKey();
            for (Assignment a : e.getValue()) {
                if (a.shift() == null) {
                    // 休息格不覆盖旧班：旧班把护士排成休息的格，补位只把缺额的人排上班，
                    // 不把已在岗的人改成休息（覆盖成休会凭空制造缺员）。
                    continue;
                }
                CallResult r = upsertCell(head, unit, date, a.shift().id(), a.nurse(), 1);
                if (r.bizCode() == 200) {
                    written++;
                } else {
                    failed++;
                    firstError = firstError == null ? date + " " + r.message() : firstError;
                }
            }
        }
        return new WriteResult(written, failed, firstError);
    }

    /**
     * 单格排班（覆盖语义）：已存在的格子带原事实 id 走更新，旧「休息」格可改成「上班」。
     * 批量补位 {@link #batch} 对已有格一律跳过，旧班钉在休息上时补不进去，缺额日就靠这一格兜底。
     */
    private CallResult upsertCell(RoleSession head, Unit unit, LocalDate date, Long shiftId,
                                  Nurse nurse, int status) {
        ObjectNode body = mapper.createObjectNode();
        body.put("unitType", unit.unitType());
        body.put("wardId", unit.id());
        body.put("employeeId", nurse.id());
        body.put("scheduleDate", date.toString());
        body.put("scheduleStatus", status);
        if (shiftId != null) {
            body.put("shiftId", shiftId);
        } else {
            body.putNull("shiftId");
        }
        body.put("remark", "仿真铺班");
        return http.post("/nursing/schedule/upsert", head.token(), body.toString());
    }

    /**
     * 一次批量铺班。返回「实际新建格数 + 失败原因」，不把失败吞进 debug 日志：
     * 全院跑的时候失败一两条看不出，写进病区结果才能定位是权限、跨科还是班次问题。
     */
    private BatchResult batch(RoleSession head, Unit unit, LocalDate date, int status, Long shiftId,
                              List<Nurse> nurses, String remark) {
        ObjectNode body = mapper.createObjectNode();
        body.put("unitType", unit.unitType());
        body.put("wardId", unit.id());
        body.put("scheduleStatus", status);
        if (shiftId != null) {
            body.put("shiftId", shiftId);
        } else {
            body.putNull("shiftId");
        }
        ArrayNode dates = body.putArray("scheduleDates");
        dates.add(date.toString());
        ArrayNode items = body.putArray("items");
        for (Nurse n : nurses) {
            ObjectNode item = items.addObject();
            item.put("employeeId", n.id());
        }
        body.put("remark", remark);
        CallResult r = http.post("/nursing/schedule/batchUpsert", head.token(), body.toString());
        if (r.bizCode() != 200) {
            // 一个人不合规（岗位到期 / 跨单元借调）会把整批带着一起失败，整天的格都写不进去，
            // 现象是「这个病区这几天一个人都没有」。拆成一人一批重试，坏的那一个单独记下。
            if (nurses.size() > 1) {
                int ok = 0;
                String firstErr = null;
                for (Nurse n : nurses) {
                    BatchResult one = batch(head, unit, date, status, shiftId, List.of(n), remark);
                    ok += one.created();
                    if (one.error() != null && firstErr == null) {
                        firstErr = one.error();
                    }
                }
                log.warn("铺班整批被拒，已按人重试 {}（{} {} status={}）：{} 成功 {} 人，{}",
                        unit.name(), date, status, ok, nurses.size(), r.message());
                return new BatchResult(ok, firstErr);
            }
            log.warn("铺班被拒（{} {} {} 人 status={}）：{}", unit.name(), date, nurses.size(), status, r.message());
            return new BatchResult(0, status + " 人 " + nurses.size() + "：" + r.message());
        }
        int created = r.data().path("createdCount").asInt(nurses.size());
        if (created == 0) {
            String msg = r.data().path("message").asText("");
            return new BatchResult(0, msg.isBlank() ? null : msg);
        }
        return new BatchResult(created, null);
    }

    private String submitWeek(RoleSession head, Unit unit, LocalDate start) {
        Map<String, Object> r = weekAction("/nursing/schedule/submitWeek", head, unit, start, "提交");
        String msg = (String) r.get("message");
        // 这周早就提交/发布过了：后端报「没有草稿可提交」，属于幂等命中，不是错误
        if (msg != null && msg.contains("草稿")) {
            return "无草稿（本周已提交过），跳过";
        }
        return msg;
    }

    private String auditWeek(Unit unit, LocalDate start) {
        String auditor = auditorFor(unit.deptId());
        // 审核人取 base 会话不切岗：科护士长岗位钉在原片区、跨片区切岗会被后端拒绝；
        // 护理部主任为全院数据范围角色，审核闸只认员工身份与角色权限，不校验岗位科室。
        String account = auditor;
        if (account == null) {
            // 未配片区科护士长的科室（如门诊部只有 2 个护理单元）走二级管理体制：护理部主任直接审核。
            // 不能降级 admin —— admin 只有 nursing:schedule:list，没有 audit，必然 403。
            String director = props.getNurseRoster().getDirector();
            account = (director != null && !director.isBlank()) ? director : props.getUsername();
            log.warn("科室 {} 未配片区护理审核人，按二级管理体制交护理部主任审核", unit.deptId());
        }
        RoleSession s = session("base", account, -1);
        Map<String, Object> r = weekAction("/nursing/schedule/auditWeek", s, unit, start, "审核发布");
        return (String) r.get("message");
    }

    private String fileWeek(Unit unit, LocalDate start) {
        String director = props.getNurseRoster().getDirector();
        if (director == null || director.isBlank()) {
            return "跳过：没配护理部主任账号";
        }
        RoleSession s = session(ROLE_DIRECTOR, director, directorDept(director));
        Map<String, Object> r = weekAction("/nursing/schedule/fileWeek", s, unit, start, "备案");
        return (String) r.get("message");
    }

    private Map<String, Object> weekAction(String path, RoleSession s, Unit unit, LocalDate start, String label) {
        ObjectNode body = mapper.createObjectNode();
        body.put("unitType", unit.unitType());
        body.put("wardId", unit.id());
        body.put("weekStart", start.toString());
        CallResult r = http.post(path, s.token(), body.toString());
        Map<String, Object> out = new LinkedHashMap<>();
        if (r.bizCode() == 200) {
            out.put("ok", true);
            out.put("message", label + "成功");
        } else {
            out.put("ok", false);
            out.put("message", label + "未成功：" + r.message());
        }
        return out;
    }

    // ───────────────────────── 审核人定位 ─────────────────────────

    /** 与后端 resolveNursingAuditorId 同口径：从本科室沿 parent_id 上溯，取第一个配了审核人的节点。 */
    private String auditorFor(long deptId) {
        long cur = deptId;
        for (int i = 0; i < 10 && cur > 0; i++) {
            String acc = props.getNurseRoster().getAuditors().get(String.valueOf(cur));
            if (acc != null) {
                return acc;
            }
            long parent = parentOf(cur);
            if (parent <= 0 || parent == cur) {
                return null;
            }
            cur = parent;
        }
        return null;
    }

    /** 门诊补班审核会话：片区审核人优先，未配片区时退护理部主任；都没有则返回 null。 */
    public RoleSession auditSession(long deptId) {
        String account = auditorFor(deptId);
        if (account == null || account.isBlank()) {
            account = props.getNurseRoster().getDirector();
        }
        if (account == null || account.isBlank()) {
            return null;
        }
        return session("base", account, -1);
    }

    /** 护理部主岗位科室：从 /auth/postList 找 10039 的岗位，找不到退回登录默认科室。 */
    private long directorDept(String username) {
        try {
            RoleSession base = session("base", username, -1);
            for (AuthClient.PostRef ref : auth.postList(base.token())) {
                if (ROLE_DIRECTOR.equals(ref.roleCode())) {
                    return ref.deptId();
                }
            }
        } catch (Exception ignored) {
            // 找不到就用默认科室，登录时后端会按主岗位兜底
        }
        return -1;
    }

    private long parentOf(long deptId) {
        Long cached = parentOf.get(deptId);
        if (cached != null) {
            return cached;
        }
        CallResult r = http.get("/system/department/getById?deptId=" + deptId, admin().token());
        long parent = r.bizCode() == 200 ? r.data().path("parentId").asLong(0) : 0;
        parentOf.put(deptId, parent);
        return parent;
    }

    // ───────────────────────── 会话 ─────────────────────────

    private RoleSession admin() {
        return session("10012", props.getUsername(), -1);
    }

    /**
     * 登录并切到指定岗位；deptId<=0 时按 postList 里该角色的第一条岗位定科室。
     *
     * <p>同一个号在多科室都有岗位（如护理部罗淑英兼骨科护士长），key 里带科室，避免串岗。
     */
    private RoleSession session(String roleCode, String username, long deptId) {
        String key = roleCode + "@" + deptId + ":" + username;
        RoleSession cached = sessions.get(key);
        if (cached != null) {
            return cached;
        }
        var base = auth.login(username, props.getPassword());
        long target = deptId;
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
        if ("base".equals(roleCode)) {
            // 只取 base token 用于查岗位清单，不再切岗
            RoleSession s = new RoleSession("base", base.token(), roleCode, target, 0, username);
            sessions.put(key, s);
            return s;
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

    private Map<String, Object> result(int code, String message) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", code);
        if (message != null) {
            out.put("message", message);
        }
        return out;
    }

    private void requireOk(CallResult r, String action) {
        if (r.bizCode() != 200) {
            throw new IllegalStateException(action + "失败：" + r.message() + "（HTTP " + r.httpStatus() + "）");
        }
    }

    private static LocalTime parseTime(String text) {
        try {
            return LocalTime.parse(text.length() >= 5 ? text.substring(0, 5) : text);
        } catch (Exception e) {
            return LocalTime.of(8, 0);
        }
    }

    // ───────────────────────── 数据结构 ─────────────────────────

    /**
     * 护理排班单元：病区（unitType=1，id=wardId）与门诊科室（unitType=2，id=deptId）。
     * deptId 为归属科室：病区取科室，门诊科室即自身。
     */
    record Unit(long id, String name, long deptId, int unitType, int occupiedBeds) {
        boolean clinic() {
            return unitType == UNIT_CLINIC;
        }
    }

    record Nurse(long id, String name, boolean inSlice) {
    }

    record Shift(long id, String name, LocalTime start, LocalTime end, int minutes, boolean night) {
    }

    record Cell(long employeeId, LocalDate date, long shiftId, int status) {
    }

    record Assignment(Nurse nurse, Shift shift) {
    }

    record Matrix(List<Nurse> nurses, List<Shift> shifts, Set<String> occupied, PublishSummary publish,
                  List<Cell> cells) {
    }

    /** 周矩阵自带的发布态汇总：判断「这周已经有人排过」用它，别靠猜格子。 */
    record PublishSummary(int draft, int pending, int published, int total) {
    }

    record Plan(Map<LocalDate, List<Assignment>> byDate, List<Map<String, Object>> gaps, int assigned,
                Map<Long, Seed> tail) {
    }

    record Seed(LocalDateTime lastEnd, LocalDate lastNightDate, int nightStreak) {
    }

    /** 本周已有上班格汇总出的避让基线。 */
    record Baseline(LocalDateTime lastEnd, LocalDate lastNightDate, int nightStreak,
                    int weekMinutes, int assignedDays, Map<LocalDate, Shift> existing) {
    }

    record BatchResult(int created, String error) {
    }

    record WriteResult(int written, int failed, String firstError) {
    }

    /** 单人排班累计：工时、已排天数、上一班结束时刻、上一班是否夜班、夜班连排。 */
    static final class NurseState {
        final Nurse nurse;
        /** 开周先手抖动：让各病区「谁先上夜班 / 谁先歇」错开，不然全院同一秒换挡。 */
        final int bias;
        int weekMinutes;
        int assignedDays;
        LocalDateTime lastEnd;
        /** 上一班是否夜班：后端只对夜班后接班判岗后休息，白班→白班不套 16h。 */
        boolean lastShiftNight;
        LocalDate lastNightDate;
        int nightStreak;
        /** 已在岗日期（本单元 occupied + db 跨单元已排班）；当天已有班就不再接第二班。 */
        final Set<LocalDate> workedDays = new LinkedHashSet<>();
        /** 本周存量在岗班按日索引：避让 16h 休息 / 连夜只看候选日之前的存量班，未来班不参与判断。 */
        final Map<LocalDate, Shift> existingByDate = new LinkedHashMap<>();

        NurseState(Nurse nurse) {
            this.nurse = nurse;
            this.bias = SimRand.r().nextInt(0, 481);
        }

        /** shift 跨零点（16:00-23:00 不跨，00:00-08:00 不跨，但 22:00-06:00 会）时按 +1 天算。 */
        void apply(Shift shift, LocalDate date) {
            LocalDateTime start = LocalDateTime.of(date, shift.start());
            LocalDateTime end = LocalDateTime.of(date, shift.end());
            if (!shift.end().isAfter(shift.start())) {
                end = end.plusDays(1);
            }
            lastEnd = end;
            lastShiftNight = shift.night();
            weekMinutes += shift.minutes();
            assignedDays++;
            workedDays.add(date);
            if (shift.night()) {
                if (lastNightDate != null && lastNightDate.equals(date.minusDays(1))) {
                    nightStreak++;
                } else {
                    nightStreak = 1;
                }
                lastNightDate = date;
            }
        }
    }
}
