package com.cs.simlab.biz.journey;

import com.cs.simlab.biz.auth.AuthClient;
import com.cs.simlab.biz.auth.Session;
import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 全院总值班仿真：四条线各归口、各排各的、另一个人审。
 *
 * <p>HIS 的总值班不是一张表铺满就完事：
 * <ul>
 *   <li>每条线（医疗/护理/行政/院领导带班）在 biz_duty_type 上挂着归口科室，排班人必须在归口科室
 *       且带 {@code org:duty:edit}，否则服务层直接拒（{@code assertDutyLineManageable}）；</li>
 *   <li>点位（biz_duty_post）自带班次、班内角色、要求的岗位类别与职务：「院领导带班」只认院级领导，
 *       「护理总值班」只认护士长以上，人不对照样拒；</li>
 *   <li>排完是草稿 → 提交审核（排班人）→ 审核发布（另一个人，{@code org:duty:audit}），
 *       自己审自己会被 {@code selfAudit} 挡掉。</li>
 * </ul>
 *
 * <p>所以这里按线配「排班账号 + 审核账号」，缺权限、缺资质、缺点位都落成一条缺口，
 * 不拿系统管理员去糊 —— 管理员能排不是因为医院允许，而是因为它豁免归口校验。
 * 每条线跑完都把缺口原样带回去，仿真台一眼能看出是数据没铺还是人没授权。
 */
public final class DutyRosterService {

    private static final Logger log = LoggerFactory.getLogger(DutyRosterService.class);

    /** 线的顺序就是值班表上从上到下的顺序。 */
    private static final List<String> LINE_ORDER = List.of("MEDICAL", "NURSING", "ADMIN", "LEADER");

    private static final Map<String, String> LINE_ALIAS = Map.of(
            "MEDICAL", "医疗总值班",
            "NURSING", "护理总值班",
            "ADMIN", "行政总值班",
            "LEADER", "院领导带班");

    private final BizSimProperties props;
    private final JsonHttp http;
    private final AuthClient auth;
    /**
     * 排班闸门：总值班是「第一个写的人」，但重跑、或门诊先铺过之后，
     * 同一个人身上可能已经压着门诊/在岗班。写之前先看他这一天还有没有空，
     * 别让 HIS 用「时间重叠」把整条线拒回来。
     */
    private final RosterGate gate;

    /** HIS 库直读人员目录：找值班候选人是「读」，一条 SQL 取全院在岗的人，不再逐个点位分页问接口。 */
    private final HisDbDirectory hisDb;

    /**
     * 全院数据范围的读取人（医务调配员）：总值班的候选人是全院各科医生，
     * 归口排班员只读得到自己科，靠他才能看到候选人在本科室的门诊/在岗班。
     */
    private volatile RoleSession wideReader;

    public void setWideReader(RoleSession session) {
        this.wideReader = session;
    }

    /** 读单元规则表（连续夜班上限）用的账号：归口排班人与审核人都不一定有 planRule:list。 */
    public void setRuleReader(RoleSession session) {
        this.gate.setRuleReader(session);
    }

    /** 排班账号按「账号 + 角色 + 科室」缓存：一条线的排班与审核共用同一批登录。 */
    private final Map<String, RoleSession> sessions = new HashMap<>();

    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile String phase = "idle";
    private volatile Map<String, Object> lastRun = Map.of("state", "还没有跑过");

    public DutyRosterService(BizSimProperties props, JsonHttp http, AuthClient auth) {
        this.props = props;
        this.http = http;
        this.auth = auth;
        this.hisDb = HisDbDirectory.from(props);
        this.gate = new RosterGate(http);
        this.gate.setArbiter(RosterArbiter.of(props));
    }

    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("running", running.get());
        out.put("phase", phase);
        out.put("lastRun", lastRun);
        return out;
    }

    /**
     * 铺总值班：默认从「今天 - daysBack」铺到「今天 + daysAhead」。
     *
     * @param daysAhead 往后铺几天，&lt;=0 用配置值
     * @param dryRun    只算不写（看缺口用）
     */
    public Map<String, Object> run(int daysAhead, boolean dryRun) {
        if (!running.compareAndSet(false, true)) {
            return Map.of("state", "busy", "message", "上一轮总值班仿真还在跑");
        }
        try {
            return doRun(daysAhead, dryRun);
        } catch (Exception e) {
            log.error("总值班仿真失败", e);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("state", "failed");
            out.put("message", e.getMessage());
            lastRun = out;
            return out;
        } finally {
            running.set(false);
            phase = "idle";
        }
    }

    public void runAsync(int daysAhead, boolean dryRun) {
        Thread.ofVirtual().name("duty-roster-sim").start(() -> run(daysAhead, dryRun));
    }

    private Map<String, Object> doRun(int daysAhead, boolean dryRun) {
        BizSimProperties.DutyRoster cfg = props.getDutyRoster();
        LocalDate today = LocalDate.now();
        int back = Math.max(0, cfg.getDaysBack());
        int ahead = daysAhead > 0 ? daysAhead : Math.max(0, cfg.getDaysAhead());
        LocalDate begin = today.minusDays(back);
        LocalDate end = today.plusDays(ahead);

        List<String> dates = new ArrayList<>();
        for (LocalDate d = begin; !d.isAfter(end); d = d.plusDays(1)) {
            dates.add(d.toString());
        }

        phase = "铺 " + begin + " ~ " + end;
        List<Map<String, Object>> lines = new ArrayList<>();
        for (String key : LINE_ORDER) {
            BizSimProperties.DutyRoster.Line lineCfg = cfg.getLines().get(key);
            if (lineCfg == null || lineCfg.getRegistrar() == null || lineCfg.getRegistrar().isBlank()) {
                lines.add(gapResult(key, "没有配排班账号：这条线归口科室还没有人拿到 org:duty:edit"));
                continue;
            }
            lines.add(runLine(key, lineCfg, dates, dryRun));
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("state", "done");
        out.put("dryRun", dryRun);
        out.put("window", begin + " ~ " + end);
        out.put("lines", lines);
        out.put("finishedAt", java.time.LocalDateTime.now().toString());
        lastRun = out;
        return out;
    }

    /** 排一条线：认类型 → 认点位 → 认人 → 排 + 提交 → 换人审。 */
    private Map<String, Object> runLine(String key, BizSimProperties.DutyRoster.Line cfg,
                                        List<String> dates, boolean dryRun) {
        phase = LINE_ALIAS.getOrDefault(key, key) + "排班";
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("line", key);
        out.put("lineName", LINE_ALIAS.getOrDefault(key, key));

        RoleSession reg;
        try {
            reg = session(cfg.getRegistrar(), cfg.getRoleCode(), cfg.getDeptId() == null ? 0 : cfg.getDeptId());
        } catch (Exception e) {
            return gapResult(key, "排班账号登不上：" + e.getMessage());
        }
        out.put("registrar", reg.realName() + "（" + cfg.getRoleCode() + "@" + cfg.getDeptId() + "）");

        // 读「这个人今天还有没有空」的账号：归口科室的排班账号只读得到本科室，
        // 所以先挂上审核账号（多是医务/院感，全院范围），读不动再退回排班账号
        List<RoleSession> readers = new ArrayList<>(3);
        if (wideReader != null && wideReader.token() != null && !wideReader.token().isBlank()) {
            readers.add(wideReader);
        }
        try {
            readers.add(session(cfg.getAuditor(), cfg.getAuditorRole(),
                    cfg.getAuditorDeptId() == null ? 0 : cfg.getAuditorDeptId()));
        } catch (Exception e) {
            log.debug("审核账号登不上，占用改由排班账号读：{}", e.getMessage());
        }
        readers.add(reg);
        gate.setShiftReaders(readers);
        gate.warmUp();

        // 1) 该账号能不能管这条线：HIS 的 /dutyType/list 会带 manageable 标记，直接照抄它的判断
        JsonNode type = null;
        CallResult types = http.get("/system/dutyType/list", reg.token());
        if (types.bizCode() == 200) {
            for (JsonNode n : types.data()) {
                if (key.equalsIgnoreCase(n.path("typeCode").asText(""))) {
                    type = n;
                    break;
                }
            }
        }
        if (type == null) {
            return gapResult(key, "HIS 里没有启用的「" + LINE_ALIAS.get(key) + "」值班类型");
        }
        if (!type.path("manageable").asBoolean(false)) {
            return gapResult(key, "当前岗位不是这条线的归口科室（归口 "
                    + type.path("manageDeptName").asText("?") + "），服务层会拒");
        }
        long typeId = type.path("id").asLong();
        out.put("dutyTypeId", typeId);

        // 2) 点位：班次/班内角色/响应形态都由点位定，排班只挑人
        List<DutyPost> posts = loadPosts(reg.token(), typeId);
        if (posts.isEmpty()) {
            return gapResult(key, "这条线没有启用的点位（biz_duty_post），先铺点位再排人");
        }
        out.put("posts", posts.size());

        // 3) 人：岗位类别 + 职务两把尺子都在类型上写着
        List<Candidate> people = loadCandidates(reg.token(), type, cfg);
        if (people.isEmpty()) {
            return gapResult(key, "找不到符合资质的人：要求岗位类别 "
                    + type.path("requiredStaffType").asText("?") + "、职务 "
                    + type.path("requiredPositions").asText("?")
                    + "（多为员工档案的岗位类别与职务对不上）");
        }
        out.put("candidates", people.size());

        // 4) 已经排过的位：已发布/已变更/调班中的不动（重复排会把发布表打成「已变更」）；
        //    草稿与待审核的补提交、补审核，别留半成品在表里
        Map<String, Existing> existing = loadExisting(reg.token(), typeId, dates);

        int planned = 0;
        int created = 0;
        int skipped = 0;
        int failed = 0;
        int reused = 0;
        int submitted = 0;
        // 让位：人在，但这一天已经被别的班占着（门诊/在岗/夜班后休息），换下一个人
        int blocked = 0;
        // 真正读到占用、做过预判的次数：0 说明闸门没取到数（权限/班次字典），别当成「没有冲突」
        int checked = 0;
        List<String> blockedWhy = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        List<Long> pendingAudit = new ArrayList<>();
        Map<Long, Integer> load = new HashMap<>();
        Map<Long, String> lastNight = new HashMap<>();
        Map<Long, String> lastAny = new HashMap<>();
        // 一天一个人的线（院领导带班）：同一天的后几个班次沿用当天已定的人
        Map<String, Candidate> dayOwner = new HashMap<>();
        // 昨天值守的人，今天要换人：24 小时制连着两天排同一个人会撞岗后休息
        Candidate yesterday = null;

        for (String date : dates) {
            for (DutyPost post : posts) {
                planned++;
                Existing old = existing.get(date + "|" + post.id());
                if (old != null) {
                    if (old.status() >= 2) {
                        skipped++;
                        continue;
                    }
                    if (old.status() == 1) {
                        pendingAudit.add(old.id());
                        continue;
                    }
                    CallResult resubmit = http.post("/system/dutyRoster/submit?id=" + old.id(), reg.token(), "{}");
                    if (resubmit.bizCode() == 200) {
                        pendingAudit.add(old.id());
                        submitted++;
                    } else {
                        failed++;
                        addOnce(errors, date + " " + post.name() + " 补提交失败：" + resubmit.message());
                    }
                    continue;
                }

                // 一个人一个位：先挑今天还没上过班的；撞上 HIS 的休息/门诊冲突就换下一个，
                // 全排不上才退回复用（统计里记 reused，别让人以为是正常轮转）
                List<Candidate> attempts = new ArrayList<>();
                Candidate owner = cfg.isOnePerDay() ? dayOwner.get(date) : null;
                if (owner != null) {
                    // 当天的位全归同一个人，半途换人就成了「白班甲、夜班乙」这种排不出来的组合
                    attempts.add(owner);
                } else if (cfg.isOnePerDay()) {
                    List<Candidate> alt = order(people, load, lastAny, lastNight, date, post);
                    if (yesterday != null) {
                        Candidate prev = yesterday;
                        alt.sort(Comparator.comparingInt(c -> c.employeeId() == prev.employeeId() ? 1 : 0));
                    }
                    attempts.addAll(alt);
                } else {
                    attempts.addAll(order(people, load, lastAny, lastNight, date, post));
                }
                Candidate pick = null;
                long id = 0;
                String lastError = null;
                for (Candidate c : attempts) {
                    // 写之前先自己判一遍：这个人这一天身上已经压着门诊/在岗/别的值班，
                    // 这一条发出去只会换回一句「时间重叠」，还占掉一次日志。
                    // dryRun 也判（只读不写），这样预演就能看到「会跳过谁」，而不是把冲突留到真跑
                    RosterGate.Day day = null;
                    if (c.deptId() > 0 && post.shiftId() > 0) {
                        day = gate.day(readers, c.deptId(), LocalDate.parse(date));
                        if (day != null) {
                            checked++;
                        }
                        String why = day == null ? null : day.blockedBy(c.employeeId(), post.shiftId());
                        if (why != null) {
                            // 换下一个人：人不够才叫缺人，人够只是排错了对象
                            blocked++;
                            if (blockedWhy.size() < 3) {
                                blockedWhy.add(c.name() + " " + date + "：" + why);
                            }
                            lastError = "在岗/休息冲突：" + why;
                            continue;
                        }
                    }
                    if (dryRun) {
                        pick = c;
                        if (day != null) {
                            // 预演也要记：同一天同一个人的第二个位（夜班）不能被当成人还在
                            day.markBusy(c.employeeId(), post.shiftId());
                        }
                        break;
                    }
                    CallResult up = upsert(reg.token(), post, c.employeeId(), date);
                    if (up.bizCode() == 200) {
                        pick = c;
                        id = up.data().path("id").asLong(0);
                        if (day != null) {
                            day.markBusy(c.employeeId(), post.shiftId());
                        }
                        break;
                    }
                    // 被拒也分种类：越权该换审核/管理账号，撞班该换人，剩下的只记一次
                    RosterGate.Verdict verdict = gate.verdict(up.bizCode(), up.message(),
                            "总值班 " + date + " " + post.name() + " 医生 " + c.name()
                                    + " 科室 " + c.deptId());
                    lastError = up.message();
                    if (verdict.giveUpPerson()) {
                        blocked++;
                        if (blockedWhy.size() < 3) {
                            blockedWhy.add(c.name() + " " + date + "：" + up.message());
                        }
                    }
                }
                if (pick == null) {
                    failed++;
                    addOnce(errors, date + " " + post.name() + "：" + lastError);
                    continue;
                }
                if (pick.reshuffled()) {
                    reused++;
                }
                created++;
                if (cfg.isOnePerDay()) {
                    dayOwner.put(date, pick);
                    yesterday = pick;
                }
                bump(load, pick.employeeId());
                lastAny.put(pick.employeeId(), date);
                if (post.night()) {
                    lastNight.put(pick.employeeId(), date);
                }
                if (dryRun || id <= 0) {
                    continue;
                }
                CallResult submit = http.post("/system/dutyRoster/submit?id=" + id, reg.token(), "{}");
                if (submit.bizCode() == 200) {
                    pendingAudit.add(id);
                    submitted++;
                } else {
                    failed++;
                    addOnce(errors, date + " " + post.name() + " 提交审核失败：" + submit.message());
                }
            }
        }

        // 5) 审核发布：换一个账号，自己审自己会被服务层的 selfAudit 挡掉
        int published = 0;
        int auditFailed = 0;
        RoleSession auditor = null;
        if (!dryRun && !pendingAudit.isEmpty()) {
            try {
                auditor = session(cfg.getAuditor(), cfg.getAuditorRole(),
                        cfg.getAuditorDeptId() == null ? 0 : cfg.getAuditorDeptId());
                out.put("auditor", auditor.realName());
            } catch (Exception e) {
                auditFailed = pendingAudit.size();
                addOnce(errors, "审核账号登不上：" + e.getMessage());
            }
        }
        for (Long id : pendingAudit) {
            if (auditor == null) {
                break;
            }
            CallResult audit = http.post("/system/dutyRoster/auditPublish?id=" + id, auditor.token(), "{}");
            if (audit.bizCode() == 200) {
                published++;
            } else {
                auditFailed++;
                addOnce(errors, "审核发布失败：" + audit.message());
            }
        }

        out.put("state", failed == 0 && auditFailed == 0 ? "ok" : "partial");
        out.put("planned", planned);
        out.put("created", created);
        out.put("skipped", skipped);
        out.put("failed", failed);
        out.put("submitted", submitted);
        out.put("reused", reused);
        out.put("blocked", blocked);
        out.put("checked", checked);
        if (!blockedWhy.isEmpty()) {
            out.put("blockedSample", blockedWhy);
        }
        out.put("published", published);
        out.put("auditFailed", auditFailed);
        if (blocked > 0) {
            // 让位是正常现象（人身上有别班），单独一行，别混进 failed 里吓人
            log.info("总值班 {} 让位 {} 人次：{}", out.get("lineName"), blocked, blockedWhy);
        }
        log.info("总值班 {} 结束：写 {} 跳 {} 让位 {} 预判 {} 失败 {}",
                out.get("lineName"), created, skipped, blocked, checked, failed);
        if (!errors.isEmpty()) {
            out.put("errors", errors);
        }
        return out;
    }

    private Map<String, Object> gapResult(String key, String reason) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("line", key);
        out.put("lineName", LINE_ALIAS.getOrDefault(key, key));
        out.put("state", "gap");
        out.put("reason", reason);
        log.info("总值班 {} 没排：{}", out.get("lineName"), reason);
        return out;
    }

    /** 点位：白班/夜班 + 主班/副班。夜班按开始时间 18:00 认，不靠名字猜。 */
    private List<DutyPost> loadPosts(String token, long typeId) {
        List<DutyPost> out = new ArrayList<>();
        CallResult r = http.get("/system/dutyPost/selectList?dutyTypeId=" + typeId, token);
        if (r.bizCode() != 200) {
            return out;
        }
        for (JsonNode n : r.data()) {
            String start = n.path("startTime").asText("");
            out.add(new DutyPost(
                    n.path("id").asLong(),
                    n.path("postName").asText(""),
                    start.startsWith("18") ? 2 : 1,
                    n.path("roleType").asInt(1),
                    n.path("shiftId").asLong(0)));
        }
        out.sort(Comparator.comparingInt(DutyPost::shiftType).thenComparingInt(DutyPost::roleType));
        return out;
    }

    /** 候选池：岗位类别 + 职务（点位上写的 required_positions 是逗号分隔的职务码）。 */
    private List<Candidate> loadCandidates(String token, JsonNode type, BizSimProperties.DutyRoster.Line cfg) {
        String staffType = type.path("requiredStaffType").asText("");
        String positions = type.path("requiredPositions").asText("");
        Map<Long, Candidate> out = new LinkedHashMap<>();
        // 读走库：一条 SQL 取该岗位类别当前在岗的人，本地去掉超管与被排除的人。
        // 接口那条是按职务码逐次分页问（每页 200 行封顶），点位多的时候既慢又会漏人。
        List<HisDbDirectory.Person> fromDb = hisDb == null ? List.of()
                : hisDb.peopleOfStaffType(parseIntOrNull(staffType), null);
        for (HisDbDirectory.Person p : fromDb) {
            if (p.empId() <= 0 || "超级管理员".equals(p.empName()) || out.containsKey(p.empId())) {
                continue;
            }
            if (cfg != null && cfg.getExcludeEmployeeIds() != null
                    && cfg.getExcludeEmployeeIds().contains(p.empId())) {
                continue;
            }
            out.put(p.empId(), new Candidate(p.empId(), p.empName(), "", p.deptId()));
        }
        if (!out.isEmpty()) {
            return new ArrayList<>(out.values());
        }
        for (String pos : positions.split(",")) {
            if (pos.isBlank()) {
                continue;
            }
            StringBuilder url = new StringBuilder("/system/employee/listPage?pageNum=1&pageSize=200&status=1&employmentStatus=1");
            if (!staffType.isBlank()) {
                url.append("&staffType=").append(URLEncoder.encode(staffType, StandardCharsets.UTF_8));
            }
            url.append("&position=").append(URLEncoder.encode(pos.trim(), StandardCharsets.UTF_8));
            CallResult r = http.get(url.toString(), token);
            if (r.bizCode() != 200) {
                continue;
            }
            for (JsonNode n : r.data().path("records")) {
                long id = n.path("id").asLong();
                String name = n.path("empName").asText("");
                // 超级管理员是给运维留的后门账号，不排进值班表
                if (id <= 0 || "超级管理员".equals(name) || out.containsKey(id)) {
                    continue;
                }
                if (cfg != null && cfg.getExcludeEmployeeIds() != null
                        && cfg.getExcludeEmployeeIds().contains(id)) {
                    continue;
                }
                out.put(id, new Candidate(id, name, n.path("positionName").asText(""), n.path("deptId").asLong(0)));
            }
        }
        return new ArrayList<>(out.values());
    }

    /** 岗位类别是字符串码（「1」/「医生」都能配）：能转成数字才走库，转不了就退回接口那条。 */
    private Integer parseIntOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(raw.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 已排的「日期|点位」→ 主键与发布态：已发布的跳过，草稿/待审核的补提交审核。 */
    private Map<String, Existing> loadExisting(String token, long typeId, List<String> dates) {
        Map<String, Existing> out = new HashMap<>();
        if (dates.isEmpty()) {
            return out;
        }
        String begin = dates.get(0);
        String end = dates.get(dates.size() - 1);
        for (int page = 1; page <= 5; page++) {
            String body = "{\"beginDate\":\"" + begin + "\",\"endDate\":\"" + end + "\",\"dutyTypeId\":" + typeId
                    + ",\"adminOnly\":true,\"pageNum\":" + page + ",\"pageSize\":200}";
            CallResult r = http.post("/system/dutyRoster/listPage", token, body);
            if (r.bizCode() != 200) {
                break;
            }
            JsonNode records = r.data().path("records");
            if (!records.isArray() || records.isEmpty()) {
                break;
            }
            for (JsonNode n : records) {
                out.put(n.path("dutyDate").asText("") + "|" + n.path("postId").asLong(),
                        new Existing(n.path("id").asLong(), n.path("publishStatus").asInt(0)));
            }
            if (records.size() < 200) {
                break;
            }
        }
        return out;
    }

    /**
     * 挑人顺序：排得少的在前；能今天没上过班的排前面，其次才轮到复用的人。
     * 真正的「能不能排」由 HIS 判（休息时长、门诊重叠），所以这里给的是尝试顺序，
     * 撞了就换下一个，而不是自己先假定谁能上。
     */
    private List<Candidate> order(List<Candidate> people, Map<Long, Integer> load,
                                  Map<Long, String> lastAny, Map<Long, String> lastNight,
                                  String date, DutyPost post) {
        List<Candidate> ordered = new ArrayList<>(people);
        ordered.sort(Comparator.comparingInt((Candidate c) -> load.getOrDefault(c.employeeId(), 0))
                .thenComparingLong(Candidate::employeeId));
        List<Candidate> fresh = new ArrayList<>();
        List<Candidate> rest = new ArrayList<>();
        for (Candidate c : ordered) {
            long id = c.employeeId();
            boolean sameDay = date.equals(lastAny.get(id));
            boolean prevNight = post.night() && date.equals(lastNight.get(id));
            if (sameDay || prevNight) {
                rest.add(c.withReshuffled(true));
            } else {
                fresh.add(c.withReshuffled(false));
            }
        }
        fresh.addAll(rest);
        return fresh;
    }

    private CallResult upsert(String token, DutyPost post, long employeeId, String date) {
        ObjectNode body = http.mapper().createObjectNode();
        body.put("postId", post.id());
        body.put("dutyDate", date);
        body.put("shiftType", post.shiftType());
        body.put("roleType", post.roleType());
        body.put("employeeId", employeeId);
        return http.post("/system/dutyRoster/dutyRosterUpsert", token, body.toString());
    }

    private RoleSession session(String username, String roleCode, long deptId) {
        String key = username + "@" + roleCode + "@" + deptId;
        RoleSession cached = sessions.get(key);
        if (cached != null) {
            return cached;
        }
        Session base = auth.login(username, props.getPassword());
        long target = deptId;
        if (target <= 0) {
            for (AuthClient.PostRef ref : auth.postList(base.token())) {
                if (roleCode.equals(ref.roleCode())) {
                    target = ref.deptId();
                    break;
                }
            }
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
        return s;
    }

    private static void bump(Map<Long, Integer> load, long id) {
        load.merge(id, 1, Integer::sum);
    }

    private static void addOnce(List<String> errors, String msg) {
        if (errors.size() < 12) {
            errors.add(msg);
        }
    }

    /** 已存在的一行：主键 + 发布态（0-草稿 1-待审核 2-已发布 3-调班中 4-已变更）。 */
    private record Existing(long id, int status) {
    }

    private record DutyPost(long id, String name, int shiftType, int roleType, long shiftId) {
        boolean night() {
            return shiftType == 2;
        }
    }

    /** 候选人：带科室，是因为「这个人今天还有没有空」要按他自己科室的出勤事实去查。 */
    private record Candidate(long employeeId, String name, String positionName, long deptId,
                             boolean reshuffled) {
        Candidate(long employeeId, String name, String positionName, long deptId) {
            this(employeeId, name, positionName, deptId, false);
        }

        Candidate withReshuffled(boolean value) {
            return new Candidate(employeeId, name, positionName, deptId, value);
        }
    }
}
