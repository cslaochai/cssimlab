package com.cs.simlab.web;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.biz.journey.ConsultActor;
import com.cs.simlab.biz.journey.ConsultActor.Act;
import com.cs.simlab.biz.journey.RolePool;
import com.cs.simlab.biz.journey.RoleSession;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 普通科间 / 药学 / 其他专科会诊闭环状态机。
 *
 * <p>营养会诊由 {@link NutritionService} 收口（类别 2），这里只处理类别 1/3/4。
 * 真实医院里会诊是受邀科室的医师接诊、查体、出结论；仿真按同一套岗位走：
 * 待应答 → 受邀本科室医师接诊；已应答 → 本科室医师写结论并回写病历。
 * 申请科室账号看得见单据，但不能替别科下结论，HIS 侧按数据范围收口，仿真侧也不拿管理员顶。
 *
 * <p>节奏也按真人来：接到单不会立刻举手，接诊后还要查体、翻检查才落结论
 * （accept/finish 两档人工耗时，按单据 id 取定值，重启前后一致）。
 * 批量的存量单因此是摊到多轮里慢慢消化，而不是一轮全接全结。
 *
 * <p>一轮三段：<b>先扫描</b>（管理员全院只读，一次拉齐待应答/已应答）→ <b>落科室</b>
 * （按 toDeptId 分桶，科室没登录医师就现场补登）→ <b>到点才动作</b>（本人在该科室的账号重登后接诊/出结论）。
 * 全院扫描接口不可用（权限收紧、接口变更）时自动退回按科室逐个轮询，功能不断。
 *
 * <p>存量测试夹具（患者缺失、夹具命名、夹具医师）不代为出结论：患者都不存在，
 * 写出来的临床结论没有落点，只会把报错每轮刷一遍。这类单在看板里单列跳过。
 */
@Service
public class ConsultService {

    private static final Logger log = LoggerFactory.getLogger(ConsultService.class);

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** HIS ConsultationStatusEnum：0 待应答 / 3 已应答 / 1 已完成 / 2 已取消。 */
    private static final int CONSULT_PENDING = 0;
    private static final int CONSULT_ACCEPTED = 3;
    /** 营养会诊由营养链路收口，这里不重复处理。 */
    private static final int CATEGORY_NUTRITION = 2;
    /** 全院扫描一次拉多少条：够覆盖一轮要处理的量即可，积压再大也是分轮消化。 */
    private static final int SCAN_PAGE_SIZE = 200;

    private final BizSimProperties props;
    private final JourneyService journey;
    private final ConsultActor actor;

    /** 单步失败冷却：键是「动作@会诊ID」，同一处报错别每轮都撞。 */
    private final Map<String, LocalDateTime> cooldown = new ConcurrentHashMap<>();
    /** 本轮观察：最近动作环形缓冲，给只读观察台用。 */
    private final Deque<Map<String, Object>> recent = new ArrayDeque<>();
    private final Map<String, Integer> todayCount = new LinkedHashMap<>();
    private LocalDate counterDate = LocalDate.now();
    private LocalDateTime lastRoundAt;
    private String lastNote = "";
    private int roundNo;

    public ConsultService(BizSimProperties props, JourneyService journey) {
        this.props = props;
        this.journey = journey;
        this.actor = new ConsultActor(new JsonHttp(props.getBaseUrl()));
    }

    private BizSimProperties.Consult cfg() {
        return props.getConsult();
    }

    // ── 主循环 ──────────────────────────────────────────────

    /**
     * 跑一轮：先把已应答的会诊出结论收口，再接诊待应答。
     * 顺序倒过来的话，同一单接诊后又得排队等下一轮，工作台中间态停留太久。
     */
    public synchronized Map<String, Object> sweep() {
        Map<String, Object> out = new LinkedHashMap<>();
        BizSimProperties.Consult c = cfg();
        lastRoundAt = LocalDateTime.now();
        roundNo++;
        resetDailyCounters();

        if (!c.isEnabled()) {
            out.put("skipped", "会诊闭环已关闭（cs-sim.consult.enabled=false）");
            lastNote = "已关闭";
            return out;
        }
        RolePool pool = ensurePool();
        if (pool == null) {
            out.put("skipped", "岗位池未就绪（HIS 未登录成功）");
            lastNote = "岗位池未就绪";
            return out;
        }

        List<Map<String, Object>> actions = new ArrayList<>();
        int[] counts = sweepConsult(pool, actions);

        out.put("round", roundNo);
        out.put("at", lastRoundAt.format(TS));
        out.put("accepted", counts[0]);
        out.put("finished", counts[1]);
        out.put("skippedFixtures", counts[2]);
        out.put("actions", actions);
        out.put("today", new LinkedHashMap<>(todayCount));
        lastNote = actions.isEmpty() ? "本轮无需推进" : actions.get(actions.size() - 1).get("summary").toString();
        return out;
    }

    private int[] sweepConsult(RolePool pool, List<Map<String, Object>> actions) {
        int accepted = 0;
        int finished = 0;
        int skipped = 0;
        int budget = Math.max(1, cfg().getMaxPerRound());
        LocalDateTime now = LocalDateTime.now();

        // ① 扫描：管理员是全院只读身份，不带 toDeptId 一次就能把全院的会诊拉齐。
        //    按科室逐个轮询看不到「发到本院其他科室」的单，先扫全量才不会漏。
        Scan scan = scanAll(pool);

        // ② 落科室：扫到哪几个科室就只处理哪几个；扫描不可用时退回按科室轮询。
        java.util.Set<Long> deptIds = new java.util.LinkedHashSet<>();
        if (scan.available()) {
            deptIds.addAll(scan.acceptedByDept.keySet());
            deptIds.addAll(scan.pendingByDept.keySet());
        } else {
            for (RoleSession s : pool.allDoctors()) {
                deptIds.add(s.deptId());
            }
        }

        for (long deptId : deptIds) {
            // 池里没有这个科室的医师就现场登一个：会诊可能发到没有出诊任务的科室
            DeptDoctor doc = doctorFor(pool, deptId);
            if (doc == null) {
                // 只记日志不计入「跳过夹具」：缺岗位是账号问题，看板上的口径别混
                int miss = scan.countOf(deptId);
                if (miss > 0) {
                    log.warn("受邀科室 {} 没有可用的医师账号，本轮 {} 条会诊单先跳过", deptId, miss);
                }
                continue;
            }

            // 1. 已应答 → 出结论（完成会诊），先做这一档。
            List<JsonNode> acceptedList = scan.available() ? scan.acceptedOf(deptId) : listOf(pool, doc, CONSULT_ACCEPTED);
            for (JsonNode n : acceptedList) {
                if (finished >= budget) {
                    break;
                }
                long id = n.path("consultationId").asLong(0);
                if (id <= 0) {
                    continue;
                }
                if (isFixture(n)) {
                    skipped++;
                    continue;
                }
                // 接诊后要床旁查体、翻检查、写意见：不到点在"查体中"，别接诊完同一秒就落结论
                if (stillBusy(n, "acceptTime", cfg().getFinishDwellMinutes(), id, "finish", now)) {
                    continue;
                }
                if (cooled("CONSULT_FINISH@" + id)) {
                    continue;
                }
                // 到点了才登：这张单真轮到本科室处理，先确认会话是新的（拿这位医生账号重登），再动单
                if (!loginIfStale(pool, doc)) {
                    continue;
                }
                Act a = actor.finish(doc.token(), id, conclusionOf(n), null);
                if (!a.ok() && expired(a)) {
                    // 会话恰好在列表和动作之间过期：重登后拿新 token 再走一次
                    if (loginIfStale(pool, doc, true)) {
                        a = actor.finish(doc.token(), id, conclusionOf(n), null);
                    }
                }
                record(actions, a, n, "普通会诊出结论");
                if (a.ok()) {
                    finished++;
                    bump("consultsFinished");
                } else {
                    markCool("CONSULT_FINISH@" + id);
                }
            }

            // 2. 待应答 → 受邀科室接诊。
            List<JsonNode> pendingList = scan.available() ? scan.pendingOf(deptId) : listOf(pool, doc, CONSULT_PENDING);
            for (JsonNode n : pendingList) {
                if (accepted >= budget) {
                    break;
                }
                long id = n.path("consultationId").asLong(0);
                if (id <= 0) {
                    continue;
                }
                if (isFixture(n)) {
                    skipped++;
                    continue;
                }
                // 接到单不会立刻举手：护士站递交、医生看到、处理手头的病人，都要分钟级的时间
                if (stillBusy(n, "applyTime", cfg().getAcceptDwellMinutes(), id, "accept", now)) {
                    continue;
                }
                if (cooled("CONSULT_ACCEPT@" + id)) {
                    continue;
                }
                if (!loginIfStale(pool, doc)) {
                    continue;
                }
                Act a = actor.accept(doc.token(), id, "已接诊，查体并查阅相关检查后给出会诊意见");
                if (!a.ok() && expired(a)) {
                    if (loginIfStale(pool, doc, true)) {
                        a = actor.accept(doc.token(), id, "已接诊，查体并查阅相关检查后给出会诊意见");
                    }
                }
                record(actions, a, n, "受邀科室接诊会诊");
                if (a.ok()) {
                    accepted++;
                    bump("consultsAccepted");
                } else {
                    markCool("CONSULT_ACCEPT@" + id);
                }
            }
        }
        return new int[]{accepted, finished, skipped};
    }

    /**
     * 全量扫描：管理员 token 拉「全院待应答 / 已应答」，按受邀科室分桶。
     *
     * <p>HIS 的 listPage 自带数据范围：管理员（10012）是全院只读，不传 toDeptId 就是全院；
     * 科室医师传自己的科室才是本科室。比「按科室逐个轮询」少一圈请求，也能发现发到
     * 没有出诊任务、没人登录的科室的单。
     */
    private Scan scanAll(RolePool pool) {
        RoleSession admin = pool.one("admin");
        if (admin == null) {
            log.warn("岗位池里没有管理员会话，本轮退回按科室轮询");
            return Scan.unavailable();
        }
        admin = pool.reloginOrSelf(admin, cfg().getTokenRefreshMinutes());
        return new Scan(scanByDept(admin, CONSULT_ACCEPTED), scanByDept(admin, CONSULT_PENDING));
    }

    /** 按状态拉全院会诊并按 toDeptId 分桶；接口不可用（无权限/异常）返回 null 由调用方退回轮询。 */
    private Map<Long, List<JsonNode>> scanByDept(RoleSession admin, int status) {
        CallResult r = actor.listAllCall(admin.token(), status, SCAN_PAGE_SIZE);
        if (r.bizCode() != 200) {
            log.warn("会诊全院扫描不可用（status={} http={} code={}），本轮退回按科室轮询：{}",
                    status, r.httpStatus(), r.bizCode(), r.message());
            return null;
        }
        Map<Long, List<JsonNode>> byDept = new LinkedHashMap<>();
        for (JsonNode n : ConsultActor.records(r)) {
            if (n.path("consultCategory").asInt(0) == CATEGORY_NUTRITION) {
                // 营养会诊由营养链路收口，这里不重复处理
                continue;
            }
            long deptId = n.path("toDeptId").asLong(0);
            if (deptId <= 0) {
                continue;
            }
            byDept.computeIfAbsent(deptId, k -> new ArrayList<>()).add(n);
        }
        return byDept;
    }

    /**
     * 受邀科室的医师会话：池里没有就按排班/员工目录补登一个。
     *
     * <p>补不上返回 null，由调用方记「缺岗位」，不拿别科医生或管理员顶——
     * HIS 侧按数据范围收口，顶了只会换来一串 403。
     */
    private DeptDoctor doctorFor(RolePool pool, long deptId) {
        RoleSession s = pool.loginDoctorForDept(deptId);
        return s == null ? null : new DeptDoctor(s);
    }

    /** 全量扫描结果：按受邀科室分好的两张单；不可用时两张都是 null，调用方退回按科室轮询。 */
    private static final class Scan {
        private final Map<Long, List<JsonNode>> acceptedByDept;
        private final Map<Long, List<JsonNode>> pendingByDept;

        private Scan(Map<Long, List<JsonNode>> acceptedByDept, Map<Long, List<JsonNode>> pendingByDept) {
            this.acceptedByDept = acceptedByDept;
            this.pendingByDept = pendingByDept;
        }

        private static Scan unavailable() {
            return new Scan(null, null);
        }

        private boolean available() {
            return acceptedByDept != null && pendingByDept != null;
        }

        private List<JsonNode> acceptedOf(long deptId) {
            return acceptedByDept.getOrDefault(deptId, List.of());
        }

        private List<JsonNode> pendingOf(long deptId) {
            return pendingByDept.getOrDefault(deptId, List.of());
        }

        private int countOf(long deptId) {
            return available() ? acceptedOf(deptId).size() + pendingOf(deptId).size() : 0;
        }
    }

    /**
     * 某个受邀科室的医师会话；401 之后会被原地换成本人重登后的新 token。
     *
     * <p>用一个小容器而不是每次重新查池子：列表与动作之间会话可能过期，
     * 换了之后后面的步骤要跟着用新的那一个。
     */
    private static final class DeptDoctor {
        private RoleSession session;

        private DeptDoctor(RoleSession session) {
            this.session = session;
        }

        private String token() {
            return session.token();
        }

        private long deptId() {
            return session.deptId();
        }
    }

    /** 拉受邀科室的待办列表；会话过期（401）就先重登再拉一次。 */
    private List<JsonNode> listOf(RolePool pool, DeptDoctor doc, int status) {
        CallResult r = actor.listCall(doc.token(), status, doc.deptId());
        if (expired(r.httpStatus(), r.bizCode())) {
            if (loginIfStale(pool, doc, true)) {
                r = actor.listCall(doc.token(), status, doc.deptId());
            }
        }
        return ConsultActor.records(r);
    }

    /**
     * 确认这个科室的会话是新的：空闲超过 token-refresh-minutes 就用该科室医师本人账号重登一次。
     *
     * <p>只在「这张单到了该本科室处理」时才调用——没有待办的科室不该因为池子旧了也去登一遍，
     * 四十多个科室挨个重登会把会话池锁住几十秒，门诊那边取会话就被卡住。
     *
     * @param force true = 不看新旧，直接重登（401 重试用）
     */
    private boolean loginIfStale(RolePool pool, DeptDoctor doc, boolean force) {
        RoleSession fresh = pool.reloginOrSelf(doc.session, force ? 0 : cfg().getTokenRefreshMinutes());
        if (fresh == null) {
            return false;
        }
        doc.session = fresh;
        return true;
    }

    private boolean loginIfStale(RolePool pool, DeptDoctor doc) {
        return loginIfStale(pool, doc, false);
    }

    /** 401 才叫会话过期；403 是越权，重登没用，只会白多记一次登录。 */
    private static boolean expired(int httpStatus, int bizCode) {
        return httpStatus == 401 || bizCode == 401;
    }

    private static boolean expired(Act a) {
        return expired(a.httpStatus() == null ? 0 : a.httpStatus(),
                a.bizCode() == null ? 0 : a.bizCode());
    }

    // ── 结论生成 ────────────────────────────────────────────

    /**
     * 按会诊理由给一段受邀科室口吻的结论：先交代查阅了什么，再给评估意见与处置方向。
     * 不写「建议加强观察」这类空话；理由里的症状与检查结果原样带上，病历才自洽。
     *
     * <p>分支按具体器官排序：先肝胆/普外科，再骨科；骨科只认腰背、骨关节这类词，
     * 不用泛化的「痛」，免得腹痛、右上腹痛被误配到骨科模板。
     */
    private String conclusionOf(JsonNode n) {
        String reason = n.path("reason").asText("");
        String toDept = n.path("toDeptName").asText("");
        String base = "查阅病史、床旁查体及相关检查（会诊理由：" + reason + "）";

        if (containsAny(reason, "咳嗽", "咳痰", "发热", "呼吸", "感染")) {
            return base + "，考虑呼吸道感染/慢性气道疾病急性加重；建议完善痰培养，复查血常规与胸部影像，"
                    + "调整抗感染方案，加强气道湿化与排痰，密切观察呼吸频率与血氧饱和度，必要时呼吸支持，本科室随诊。";
        }
        if (containsAny(reason, "胸闷", "心悸", "ST-T", "心电", "缺血")) {
            return base + "，评估为心肌缺血/心律失常可能；建议复查十二导联心电图、完善动态心电图及心肌酶谱，"
                    + "监测血压与心率，必要时心内科进一步评估，本科室随诊。";
        }
        if (containsAny(reason, "黄疸", "肝功", "右上腹", "结石", "肝胆")) {
            return base + "，评估肝胆系统病变；建议完善肝胆超声/CT，复查肝功能与胆红素，明确梗阻或结石部位，"
                    + "必要时手术干预，本科室随诊。";
        }
        if (containsAny(reason, "腹痛", "腹部", "呕吐", "急腹", "压痛")) {
            return base + "，结合腹部影像暂未见明确急诊手术指征；建议禁食补液、复查血常规与腹部体征，"
                    + "外科密切随诊，出现腹膜刺激征及时手术探查。";
        }
        if (containsAny(reason, "腰背", "腰", "活动受限", "骨", "关节")) {
            return base + "，评估腰椎/骨关节病变；建议卧床制动、理疗镇痛，完善相关影像检查，骨科随诊，必要时进一步处理。";
        }
        if (containsAny(reason, "肿物", "结节", "颈部", "甲状腺", "乳腺")) {
            return base + "，评估甲状腺/乳腺结节；建议按影像分级进一步穿刺活检或定期随诊，完善相关检查，本科室随访。";
        }
        return base + "，目前病情稳定，建议申请科室按上述方向继续观察与处置，出现病情变化及时再请会诊，"
                + toDept + "随诊。";
    }

    private static boolean containsAny(String text, String... keys) {
        if (text == null) {
            return false;
        }
        for (String k : keys) {
            if (text.contains(k)) {
                return true;
            }
        }
        return false;
    }

    // ── 夹具甄别 ────────────────────────────────────────────

    /**
     * 存量测试夹具：患者缺失、入院单缺失、理由为空，或患者/申请医生是夹具命名。
     * 这类单在 HIS 侧回写病历会直接报错，仿真不代为编造临床结论，单列跳过。
     */
    private boolean isFixture(JsonNode n) {
        long admissionId = n.path("admissionId").asLong(0);
        String name = n.path("patientName").asText("");
        String reason = n.path("reason").asText("");
        String applyDoc = n.path("applyDoctorName").asText("");
        if (admissionId <= 0 || name.isBlank() || reason.isBlank()) {
            return true;
        }
        if (name.startsWith("P5") || name.startsWith("行标") || name.contains("夹具")) {
            return true;
        }
        return "夹具医师".equals(applyDoc);
    }

    // ── 只读状态 ────────────────────────────────────────────

    /** 观察台数据：链路在跑什么、今天接诊/完成多少、各受邀科室岗位。 */
    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        BizSimProperties.Consult c = cfg();
        m.put("enabled", c.isEnabled());
        m.put("auto", c.isAuto());
        m.put("tickMinutes", c.getTickMinutes());
        m.put("round", roundNo);
        m.put("lastRoundAt", lastRoundAt == null ? null : lastRoundAt.format(TS));
        m.put("lastNote", lastNote);
        m.put("today", new LinkedHashMap<>(todayCount));

        Map<String, Object> roles = new LinkedHashMap<>();
        RolePool pool = journey.pool();
        if (pool != null) {
            List<RoleSession> docs = pool.allDoctors();
            roles.put("doctors", docs.stream().map(s -> s.realName() + "@" + s.deptId()).toList());
        }
        m.put("roles", roles);

        List<Map<String, Object>> recentRows;
        synchronized (recent) {
            recentRows = new ArrayList<>(recent);
        }
        m.put("recent", recentRows);
        return m;
    }

    // ── 真人节奏 ────────────────────────────────────────────

    /**
     * 这张单在「人工耗时」内还没轮到处理。
     *
     * <p>两个时点都取 HIS 上单据自己的时间（applyTime / acceptTime），不在仿真侧另存计时器：
     * 进程重启、换实例接手，节奏都接着原来的单算，不会因为重启把等待清零。
     *
     * @param timeField 计算起点的字段：接诊看申请时间，出结论看接诊时间
     * @param range     耗时区间（分钟），按单据 id 取定值
     * @return true = 还没到点，本轮别动它
     */
    private boolean stillBusy(JsonNode n, String timeField, int[] range, long id, String salt, LocalDateTime now) {
        LocalDateTime from = timeOf(n, timeField);
        if (from == null) {
            // 存量行没有这个时间就没法谈节奏，交回状态机按轮次推
            return false;
        }
        return now.isBefore(from.plusMinutes(dwellMinutes(range, id, salt)));
    }

    /**
     * 每张单的人工耗时：同一个 id 每次都算同一个值，不是每轮重新摇骰子——
     * 否则这张单会在「到点 / 没到点」之间来回跳，看板与留痕全是抖动。
     */
    private static int dwellMinutes(int[] range, long id, String salt) {
        if (range == null || range.length < 2) {
            return 0;
        }
        int lo = Math.max(0, Math.min(range[0], range[1]));
        int hi = Math.max(range[0], range[1]);
        if (hi <= lo) {
            return lo;
        }
        long seed = id * 1_000_003L + salt.hashCode();
        return lo + (int) Math.floorMod(seed, (long) (hi - lo + 1));
    }

    /** 列表里的时间字段：HIS 出的是 yyyy-MM-dd HH:mm:ss，个别接口给 ISO 带 T，两种都认。 */
    private static LocalDateTime timeOf(JsonNode n, String field) {
        JsonNode v = n.path(field);
        if (v.isMissingNode() || v.isNull()) {
            return null;
        }
        String s = v.asText("");
        if (s.length() < 19) {
            return null;
        }
        try {
            return LocalDateTime.parse(s.substring(0, 19).replace('T', ' '), TS);
        } catch (Exception e) {
            return null;
        }
    }

    // ── 内部工具 ────────────────────────────────────────────

    /**
     * 岗位池是否已经能接诊：受邀科室得有医师会话，池子空着推也只会记一条「未就绪」。
     *
     * <p>只做读判断，不在这里触发登录——补登录由 {@code ensurePool()} 在真要推进时做，
     * 免得节拍器启动早期和门诊链路的装配撞在一起重复登四十多个账号。
     */
    public boolean poolReady() {
        RolePool pool = journey.pool();
        return pool != null && !pool.allDoctors().isEmpty();
    }

    private RolePool ensurePool() {
        RolePool pool = journey.pool();
        if (pool == null || pool.snapshot().isEmpty()) {
            try {
                journey.init(false);
            } catch (Exception e) {
                log.debug("岗位池初始化失败：{}", e.getMessage());
            }
            pool = journey.pool();
        }
        return pool;
    }

    private void resetDailyCounters() {
        LocalDate today = LocalDate.now();
        if (!today.equals(counterDate)) {
            counterDate = today;
            todayCount.clear();
        }
    }

    private void bump(String key) {
        todayCount.merge(key, 1, Integer::sum);
    }

    private void record(List<Map<String, Object>> actions, Act a, JsonNode n, String summary) {
        String name = n.path("patientName").asText("");
        long admissionId = n.path("admissionId").asLong(0);
        String no = n.path("consultationNo").asText("");
        Map<String, Object> row = actRow(a, name, admissionId, summary + " " + no);
        actions.add(row);
        push(row);
        if (!a.ok()) {
            bump("fails");
        }
    }

    private Map<String, Object> actRow(Act a, String patientName, long admissionId, String summary) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("at", LocalDateTime.now().format(TS));
        row.put("step", a.step());
        row.put("ok", a.ok());
        row.put("ms", a.ms());
        row.put("summary", summary);
        row.put("patient", patientName == null ? "" : patientName);
        row.put("admissionId", admissionId);
        if (!a.ok()) {
            row.put("error", "HTTP " + a.httpStatus() + " / " + a.bizCode() + " " + a.message());
        }
        return row;
    }

    private void push(Map<String, Object> row) {
        synchronized (recent) {
            recent.addFirst(row);
            while (recent.size() > 40) {
                recent.removeLast();
            }
        }
    }

    private boolean cooled(String key) {
        LocalDateTime until = cooldown.get(key);
        return until != null && until.isAfter(LocalDateTime.now());
    }

    private void markCool(String key) {
        cooldown.put(key, LocalDateTime.now().plusMinutes(Math.max(1, cfg().getCooldownMinutes())));
    }
}
