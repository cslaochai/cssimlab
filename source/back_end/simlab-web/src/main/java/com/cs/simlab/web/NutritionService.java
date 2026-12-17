package com.cs.simlab.web;

import java.util.Random;
import com.cs.simlab.common.util.SimRand;

import java.util.Random;
import com.cs.simlab.biz.config.BizSimProperties;
import java.util.Random;
import com.cs.simlab.biz.journey.InpatientWardActor.WardContext;
import java.util.Random;
import com.cs.simlab.biz.journey.NutritionActor;
import java.util.Random;
import com.cs.simlab.biz.journey.NutritionActor.Act;
import java.util.Random;
import com.cs.simlab.biz.journey.RolePool;
import java.util.Random;
import com.cs.simlab.biz.journey.RoleSession;
import java.util.Random;
import com.cs.simlab.common.http.JsonHttp;
import java.util.Random;
import com.cs.simlab.persist.SimPersistService;
import java.util.Random;
import com.cs.simlab.persist.entity.SimRunInstance;
import java.util.Random;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.Random;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Random;
import org.slf4j.Logger;
import java.util.Random;
import org.slf4j.LoggerFactory;
import java.util.Random;
import org.springframework.stereotype.Service;

import java.util.Random;
import java.time.LocalDate;
import java.util.Random;
import java.time.LocalDateTime;
import java.util.Random;
import java.time.LocalTime;
import java.util.Random;
import java.time.format.DateTimeFormatter;
import java.util.Random;
import java.util.ArrayDeque;
import java.util.Random;
import java.util.ArrayList;
import java.util.Random;
import java.util.Deque;
import java.util.Random;
import java.util.LinkedHashMap;
import java.util.Random;
import java.util.LinkedHashSet;
import java.util.Random;
import java.util.List;
import java.util.Random;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 营养科链路的状态机（筛查 → 膳食医嘱 → 营养科接收 → 订餐 → 配餐/配送/签收 → 会诊 → 月报），
 * 外加双向转诊。
 *
 * <p>为什么做成独立链路而不是塞进住院状态机：住院状态机管的是「这个人在病房里第几天、医嘱开到哪」，
 * 营养科管的是「这个人的饭和营养方案走到哪一步」，两边节奏不同——一个人在院 26 小时，
 * 但今天的三餐、今天下午的营养会诊都要各自走完。两条状态机都以 HIS 为业务正本，互不写对方的数据。
 *
 * <p>患者来源只有一处：住院状态机落库的在途实例（{@code listRunning("INPATIENT")}）。
 * 营养科不自己造病人——真实医院里营养科也没有「凭空收治」这回事。
 *
 * <p>每轮只往前推一档，和住院状态机一致：一轮把所有阶段跑完，看板上就只剩终态，
 * 中间的「待接收」「待配餐」「已配送」根本来不及被人看见。
 */
@Service
public class NutritionService {

    private static final Logger log = LoggerFactory.getLogger(NutritionService.class);

    private static final String WARD_BIZ = "INPATIENT";
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** HIS ConsultationStatusEnum：0 待应答 / 3 已应答 / 1 已完成 / 2 已取消。 */
    private static final int CONSULT_PENDING = 0;
    private static final int CONSULT_ACCEPTED = 3;

    /** HIS NutritionRules 的占位饮食类型：医嘱没写清时派生出来的，「待指定饮食」不能被接收。 */
    private static final String TO_DETERMINE = "TO_DETERMINE";

    /** 餐次 → 各阶段的钟点：几点开始配餐、几点出仓、几点签收。 */
    private static final Map<Integer, LocalTime[]> MEAL_WINDOW = Map.of(
            1, new LocalTime[]{LocalTime.of(6, 0), LocalTime.of(6, 40), LocalTime.of(7, 10)},
            2, new LocalTime[]{LocalTime.of(10, 30), LocalTime.of(11, 0), LocalTime.of(11, 30)},
            3, new LocalTime[]{LocalTime.of(16, 20), LocalTime.of(16, 50), LocalTime.of(17, 20)},
            4, new LocalTime[]{LocalTime.of(14, 0), LocalTime.of(14, 20), LocalTime.of(14, 40)});

    /** 饮食类型 → 配餐内容（食堂按饮食类型出餐，不是按人点菜）。 */
    private static final Map<String, String> DISH = Map.of(
            "NORMAL", "米饭 150g、清炒时蔬、蒸蛋、冬瓜瘦肉汤",
            "SOFT", "软米饭 150g、肉末豆腐、清蒸南瓜、蛋花汤",
            "HALF_LIQUID", "瘦肉粥 300ml、蒸蛋、菜泥",
            "DIABETES", "杂粮饭 120g、清蒸鲈鱼、焯拌菠菜、无糖豆浆",
            "LOW_SALT", "米饭 150g、清蒸鸡胸、白灼菜心（无盐）、冬瓜汤（低钠）",
            "HIGH_PROTEIN", "米饭 180g、香煎鳕鱼、牛奶 250ml、乳清蛋白 20g",
            "KIDNEY", "低蛋白米饭 100g、清炒西葫芦、藕粉",
            "GOUT", "米饭 150g、蒸蛋、焯青菜、牛奶 200ml（忌高嘌呤）");

    private static final String[] UP_HOSPITALS = {"中南大学湘雅二医院", "湖南省人民医院", "中南大学湘雅医院"};
    private static final String[] DOWN_HOSPITALS = {"长沙市开福区望麓园街道社区卫生服务中心",
            "长沙市岳麓区梅溪湖街道社区卫生服务中心"};

    private final BizSimProperties props;
    private final JourneyService journey;
    private final SimPersistService persist;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final NutritionActor actor;

    /** 单步失败冷却：键是「动作@admissionId」，同一处报错别每轮都撞。 */
    private final Map<String, LocalDateTime> cooldown = new ConcurrentHashMap<>();
    /** 今天已经跑过哪几件「一天一次」的事。 */
    private LocalDate lastMealGenDate;
    private LocalDate lastStatsDate;

    /** 本轮观察：最近动作环形缓冲，给只读观察台用。 */
    private final Deque<Map<String, Object>> recent = new ArrayDeque<>();
    private final Map<String, Integer> todayCount = new LinkedHashMap<>();
    private LocalDate counterDate = LocalDate.now();
    private LocalDateTime lastRoundAt;
    private String lastNote = "";
    private int roundNo;
    /** 记录见过的住院单：上一轮在、这一轮不在，就按出院停餐处理。 */
    private final Set<Long> seenAdmissions = new LinkedHashSet<>();

    public NutritionService(BizSimProperties props, JourneyService journey,
                            SimPersistService persist) {
        this.props = props;
        this.journey = journey;
        this.persist = persist;
        // 和住院/急诊几个仿真服务一样：HTTP 客户端按 HIS 地址自己建，不做成 Spring Bean，
        // 免得开关、端口这些配置在多处各读一遍。
        this.actor = new NutritionActor(new JsonHttp(props.getBaseUrl()));
    }

    private BizSimProperties.Nutrition cfg() {
        return props.getNutrition();
    }

    // ── 主循环 ──────────────────────────────────────────────

    /**
     * 跑一轮。
     *
     * <p>顺序有讲究：先把「人还在病房」的账对完（新入院的登记筛查、出院的人停餐），
     * 再推单据状态，最后才是订餐和月报这种按天一次的事——否则刚停餐的人又被配了一餐。
     */
    public synchronized Map<String, Object> sweep() {
        Map<String, Object> out = new LinkedHashMap<>();
        BizSimProperties.Nutrition c = cfg();
        lastRoundAt = LocalDateTime.now();
        roundNo++;
        resetDailyCounters();

        if (!c.isEnabled()) {
            out.put("skipped", "营养科链路已关闭（cs-sim.nutrition.enabled=false）");
            lastNote = "已关闭";
            return out;
        }
        RolePool pool = ensurePool();
        if (pool == null) {
            out.put("skipped", "岗位池未就绪（HIS 未登录成功）");
            lastNote = "岗位池未就绪";
            return out;
        }
        RoleSession nutri = pool.nutritionist();
        if (nutri == null) {
            out.put("skipped", "缺营养师岗位（accounts.yaml 的 nutritionist / 角色 10031）");
            lastNote = "缺营养师岗位";
            return out;
        }

        List<WardContext> patients = inWardPatients();
        List<Map<String, Object>> actions = new ArrayList<>();

        // 1. 出院停餐：上一轮在、这一轮不在的住院单，方案不能继续供餐。
        stopForDischarged(pool, nutri, patients, actions);

        // 2. 在院患者逐位推进一档：筛查 → 膳食方案 → 营养科接收 → 会诊。
        int budget = Math.max(1, c.getMaxPatientsPerRound());
        int handled = 0;
        for (WardContext p : patients) {
            if (handled >= budget) {
                break;
            }
            if (p.admissionId <= 0) {
                continue;
            }
            String step = advanceOne(pool, nutri, p, actions);
            if (step != null) {
                handled++;
            }
        }

        // 3. 营养科待接收清单：医嘱校对派生出来的膳食方案全在这里排队，不处理就配不出餐。
        String pendingNote = sweepPendingPlans(nutri, actions);

        // 3.1 营养会诊待办：接诊 → 出结论。
        sweepConsults(nutri, actions);

        // 4. 订餐：每轮都跑一次生成（接口本身幂等，只补没生成过的），再按钟点推进状态。
        Map<String, Object> meals = sweepMeals(nutri, actions);

        // 5. 营养指标：每月一次，当天只跑一遍。
        sweepStats(nutri, actions);

        // 6. 双向转诊：确认、完成、取消，外加本轮是否新开一单。
        Map<String, Object> referrals = sweepReferrals(pool, patients, actions);

        out.put("round", roundNo);
        out.put("at", lastRoundAt.format(TS));
        out.put("patients", patients.size());
        out.put("pending", pendingNote);
        out.put("actions", actions);
        out.put("meals", meals);
        out.put("referrals", referrals);
        out.put("today", new LinkedHashMap<>(todayCount));
        lastNote = actions.isEmpty() ? "本轮无需推进" : actions.get(actions.size() - 1).get("summary").toString();
        return out;
    }

    /**
     * 营养科工作台的「待接收」清单。
     *
     * <p>不依赖病区状态机：医嘱校对一过，HIS 就派生出一条 confirmStatus=0 的膳食方案，
     * 营养师按清单接收（或退回、或先指定饮食类型），食堂才配得出这一餐。
     * 「待指定饮食」的方案营养科收不了，先按病情改成常规类型再接收——这是营养师在 HIS 上的正常动作。
     */
    private String sweepPendingPlans(RoleSession nutri, List<Map<String, Object>> actions) {
        com.cs.simlab.common.http.CallResult r = actor.pendingPlansCall(nutri.token());
        String note = "code=" + r.bizCode() + " total=" + (r.data() == null ? "-" : r.data().path("total").asText("-"));
        if (r.bizCode() != 200) {
            fail(actions, "DIET_PENDING", null, "待接收清单读取失败：" + r.message(), null);
            return note;
        }
        List<JsonNode> pending = new ArrayList<>();
        if (r.data() != null && r.data().path("records").isArray()) {
            r.data().path("records").forEach(pending::add);
        }
        int budget = Math.max(1, cfg().getMaxPatientsPerRound() * 3);
        int done = 0;
        java.util.Set<Long> seenAdm = new java.util.HashSet<>();
        for (JsonNode n : pending) {
            if (done >= budget) {
                break;
            }
            long planId = n.path("id").asLong(0);
            if (planId <= 0) {
                continue;
            }
            long admissionId = n.path("admissionId").asLong(0);
            // 一个住院单可能因为几次改医嘱留下多条待接收方案：一轮只处理一条，
            // 否则同一个人这轮既被退回又被接收，工作台上看是自相矛盾的。
            if (admissionId > 0 && !seenAdm.add(admissionId)) {
                continue;
            }
            done++;
            String patientName = n.path("patientName").asText("");
            String dietCode = n.path("dietCode").asText("");
            if (TO_DETERMINE.equals(dietCode)) {
                Act adj = actor.dietAdjust(nutri.token(), planId, admissionId, "NORMAL",
                        "医嘱未写明饮食类型，营养科按普通饮食指定");
                record(actions, adj, patientName, admissionId, "待指定饮食 → 普通饮食");
                if (!adj.ok()) {
                    continue;
                }
            }
            boolean accept = SimRand.r().nextDouble() < cfg().getDietAcceptRatio();
            Act a = actor.dietConfirm(nutri.token(), planId, accept,
                    accept ? null : "饮食类型与病情不符，请核对后重新提交");
            record(actions, a, patientName, admissionId, accept ? "营养科接收膳食方案" : "营养科退回膳食方案");
            if (a.ok()) {
                bump(accept ? "dietAccepted" : "dietRejected");
            }
        }
        return note;
    }

    /**
     * 营养科的会诊待办：先把「待应答」接诊，再把「已应答」出结论。
     *
     * <p>会诊是营养科最容易被落下的单据——护士长一发起，营养师不接，单据就永远停在待应答。
     * 这里按 HIS 工作台的待办清单闭环，不依赖病区实例。
     */
    private void sweepConsults(RoleSession nutri, List<Map<String, Object>> actions) {
        int budget = Math.max(1, cfg().getMaxPatientsPerRound());
        // 已应答 → 出结论（会诊完成），先做这一档，避免同一单接诊后又排队等下一轮。
        closeConsults(nutri, actions, CONSULT_ACCEPTED, budget);
        acceptConsults(nutri, actions, budget);
    }

    private void acceptConsults(RoleSession nutri, List<Map<String, Object>> actions, int budget) {
        com.cs.simlab.common.http.CallResult r = actor.consultTodoCall(nutri.token(), CONSULT_PENDING);
        if (r.bizCode() != 200 || r.data() == null || !r.data().path("records").isArray()) {
            if (r.bizCode() != 200) {
                fail(actions, "CONSULT_PENDING", null, "营养会诊待应答清单读取失败：" + r.message(), null);
            }
            return;
        }
        int done = 0;
        for (JsonNode n : r.data().path("records")) {
            if (done >= budget) {
                break;
            }
            long id = n.path("consultationId").asLong(0);
            if (id <= 0 || isFixtureConsult(n)) {
                continue;
            }
            if (cooled("CONSULT_ACCEPT@" + id)) {
                continue;
            }
            done++;
            Act a = actor.consultAccept(nutri.token(), id, "营养科已接诊，正在评估营养状况");
            record(actions, a, n.path("patientName").asText(""), n.path("admissionId").asLong(0), "营养科接诊会诊");
            if (a.ok()) {
                bump("consultsAccepted");
            } else {
                markCool("CONSULT_ACCEPT@" + id);
            }
        }
    }

    private void closeConsults(RoleSession nutri, List<Map<String, Object>> actions, int status, int budget) {
        com.cs.simlab.common.http.CallResult r = actor.consultTodoCall(nutri.token(), status);
        if (r.bizCode() != 200 || r.data() == null || !r.data().path("records").isArray()) {
            return;
        }
        int done = 0;
        for (JsonNode n : r.data().path("records")) {
            if (done >= budget) {
                break;
            }
            long id = n.path("consultationId").asLong(0);
            if (id <= 0 || isFixtureConsult(n)) {
                continue;
            }
            if (cooled("CONSULT_FINISH@" + id)) {
                continue;
            }
            done++;
            long admissionId = n.path("admissionId").asLong(0);
            String dietName = "均衡饮食";
            List<JsonNode> plans = quiet(() -> actor.planList(nutri.token(), admissionId));
            if (!plans.isEmpty()) {
                String name = plans.get(0).path("dietName").asText("");
                if (!name.isBlank()) {
                    dietName = name;
                }
            }
            String conclusion = "已查看营养风险筛查与会诊申请，建议经口进食「" + dietName
                    + "」，每日监测体重与前白蛋白，一周后复评营养风险。";
            Act a = actor.consultFinish(nutri.token(), id, conclusion);
            record(actions, a, n.path("patientName").asText(""), admissionId, "营养会诊出结论");
            if (a.ok()) {
                bump("consultsFinished");
            } else {
                markCool("CONSULT_FINISH@" + id);
            }
        }
    }

    /**
     * 存量测试夹具：患者/入院单缺失、理由为空，或患者与申请医生是夹具命名。
     * 这类单回写病历必然报错，不每轮重复撞；营养会诊与普通会诊同一套甄别口径。
     */
    private boolean isFixtureConsult(JsonNode n) {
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

    /**
     * 推进一位患者的一档。
     *
     * @return 推进了哪一档（null 表示这一位本轮没有可推的事）
     */
    private String advanceOne(RolePool pool, RoleSession nutri, WardContext p, List<Map<String, Object>> actions) {
        List<JsonNode> screens = quiet(() -> actor.screenList(nutri.token(), p.admissionId));
        if (screens.isEmpty()) {
            RoleSession nurse = pool.wardNurseFor(p.deptId);
            if (nurse == null) {
                return fail(actions, "SCREEN", p, "缺本科室护理岗位（科室 " + p.deptId + "）", null);
            }
            int[] score = nrs2002();
            Act a = actor.screen(nurse.token(), p.admissionId, score[0], score[1], 0,
                    rnd(158, 178), rnd(48, 82), rnd(0, 8), 1);
            record(actions, a, p, "NRS2002 " + (score[0] + score[1]) + " 分");
            if (a.ok()) {
                bump("screens");
                return "SCREEN";
            }
            return null;
        }

        JsonNode screen = screens.get(0);
        int total = screen.path("totalScore").asInt(0);
        boolean highRisk = screen.path("riskFlag").asInt(0) == 1;

        List<JsonNode> plans = quiet(() -> actor.planList(nutri.token(), p.admissionId));
        JsonNode active = plans.stream()
                .filter(x -> x.path("planStatus").asInt(0) == 1)
                .findFirst().orElse(null);

        // 膳食方案的正规来源是「营养医嘱校对派生」：HIS 只在 orderClass=10（临床营养）的医嘱
        // 校对通过时派生方案，且派生出来是「待接收」——营养科工作台上要收的单就是这么来的。
        // 所以方案为空大多只是护士还没核对到，本轮先等；超过 90 分钟仍没有，才兜底手工登记。
        if (active == null) {
            if (minutesInWard(p) < 90) {
                return null;
            }
            RoleSession nurse = pool.wardNurseFor(p.deptId);
            if (nurse == null) {
                return fail(actions, "DIET_PLAN", p, "缺本科室护理岗位", null);
            }
            String code = dietCodeOf(p, total);
            Act a = actor.dietPlan(nurse.token(), p.admissionId, code,
                    "营养医嘱未派生方案，护士按 NRS2002（" + total + " 分）手工补登");
            record(actions, a, p, code);
            if (a.ok()) {
                bump("dietPlans");
                return "DIET_PLAN";
            }
            return null;
        }

        long planId = active.path("id").asLong(0);
        int confirm = active.path("confirmStatus").asInt(0);
        String currentCode = active.path("dietCode").asText("");
        String wantCode = dietCodeOf(p, total);

        // 待接收：营养科先核饮食类型。占位「待指定饮食」必须改；与病情明显不符的按概率调整。
        // 调整与接收分成两轮，是为了留下「营养师改过类型」的痕迹，而不是一步变绿。
        if (confirm == 0 && !wantCode.equals(currentCode)) {
            boolean placeholder = currentCode.isBlank() || "TO_DETERMINE".equals(currentCode);
            if (placeholder || SimRand.r().nextDouble() < 0.6) {
                Act a = actor.dietAdjust(nutri.token(), planId, p.admissionId, wantCode,
                        "营养科核对会诊结论，饮食类型调整为「" + wantCode + "」");
                record(actions, a, p, currentCode + " → " + wantCode);
                if (a.ok()) {
                    bump("dietAdjusted");
                    return "DIET_ADJUST";
                }
                return null;
            }
        }

        if (confirm == 0) {
            boolean accept = SimRand.r().nextDouble() < cfg().getDietAcceptRatio();
            Act a = actor.dietConfirm(nutri.token(), planId, accept,
                    accept ? null : "饮食类型与病情不符，请核对后重新提交");
            record(actions, a, p, accept ? "营养科接收" : "营养科退回");
            if (a.ok()) {
                bump(accept ? "dietAccepted" : "dietRejected");
                return accept ? "DIET_ACCEPT" : "DIET_REJECT";
            }
            return null;
        }

        // 营养会诊：高风险必做，低风险按比例也造几单（临床上会诊不只看评分）。
        List<JsonNode> consults = quiet(() -> actor.consultList(nutri.token(), p.admissionId));
        JsonNode open = consults.stream()
                .filter(x -> x.path("consultCategory").asInt(0) == 2)
                .filter(x -> {
                    // HIS 口径：0 待应答 / 3 已应答 / 1 已完成 / 2 已取消，只有前两种是未闭环
                    int s = x.path("consultStatus").asInt(-1);
                    return s == CONSULT_PENDING || s == CONSULT_ACCEPTED;
                })
                .findFirst().orElse(null);
        boolean wantConsult = highRisk
                || SimRand.r().nextDouble() < cfg().getConsultExtraRatio();
        if (open == null) {
            if (!wantConsult) {
                return null;
            }
            RoleSession head = pool.headNurseFor(p.deptId);
            if (head == null) {
                return fail(actions, "CONSULT_APPLY", p, "缺本科室护士长岗位（会诊发起只授给 10021）", null);
            }
            Act a = actor.consultApply(head.token(), p.admissionId, cfg().getNutritionDeptId(),
                    p.doctorId, "NRS2002 评分 " + total + " 分" + (highRisk ? "，存在营养风险" : "")
                            + "，请营养科会诊制定营养支持方案", !highRisk);
            record(actions, a, p, "护士长发起的营养会诊");
            if (a.ok()) {
                bump("consultsApplied");
                return "CONSULT_APPLY";
            }
            return null;
        }

        long consultId = open.path("consultationId").asLong(0);
        int consultStatus = open.path("consultStatus").asInt(0);
        if (consultStatus == CONSULT_PENDING) {
            Act a = actor.consultAccept(nutri.token(), consultId, "营养科已接诊，正在评估营养状况");
            record(actions, a, p, "营养科接诊");
            if (a.ok()) {
                bump("consultsAccepted");
                return "CONSULT_ACCEPT";
            }
            return null;
        }
        if (consultStatus == CONSULT_ACCEPTED) {
            Act a = actor.consultFinish(nutri.token(), consultId, conclusionOf(total, p.diagnosisName));
            record(actions, a, p, "会诊结论");
            if (a.ok()) {
                bump("consultsFinished");
                return "CONSULT_FINISH";
            }
        }
        return null;
    }

    // ── 订餐配送 ────────────────────────────────────────────

    private Map<String, Object> sweepMeals(RoleSession nutri, List<Map<String, Object>> actions) {
        Map<String, Object> out = new LinkedHashMap<>();
        LocalDate today = LocalDate.now();
        BizSimProperties.Nutrition c = cfg();

        // 生成：每轮都调一次。HIS 侧只补没生成过的（已配送/已签收的人整体跳过），
        // 这样新入院、新接收的方案在下一轮就有餐单，而不是等到明天；一轮不跑今天就没有这个人的饭。
        if (LocalDateTime.now().getHour() >= c.getMealGenerateHour()) {
            Act a = actor.mealGenerate(nutri.token(), today);
            if (a.ok()) {
                int n = a.count("generatedCount");
                out.put("generated", n);
                if (n > 0) {
                    bump("mealsGenerated", n);
                    push(actRow(a, null, "生成当日餐单 " + n + " 条"));
                }
                markMealGen(today);
            } else if (!cooling("MEAL_GENERATE@0")) {
                // 生成失败（比如科室数据范围异常）本轮不重试，冷却后再来。
                push(actRow(a, null, "生成餐单失败：" + a.message()));
            }
        }

        List<JsonNode> meals = quiet(() -> actor.mealList(nutri.token(), today));
        out.put("orders", meals.size());
        LocalDateTime now = LocalDateTime.now();
        int budget = Math.max(1, c.getMealAdvancePerRound());
        Map<Integer, List<Long>> prepare = new LinkedHashMap<>();
        Map<Integer, List<Long>> deliver = new LinkedHashMap<>();
        Map<Integer, List<Long>> sign = new LinkedHashMap<>();
        List<Long> stale = new ArrayList<>();
        for (JsonNode m : meals) {
            long id = m.path("id").asLong(0);
            int type = m.path("mealType").asInt(1);
            int status = m.path("deliverStatus").asInt(0);
            if (id <= 0 || status == 4) {
                continue;
            }
            LocalTime[] w = MEAL_WINDOW.getOrDefault(type, MEAL_WINDOW.get(1));
            if (status == 0) {
                // 过了签收点两小时还没出仓：这餐食堂已经不做了，按超时取消，别让页面上挂着隔夜的单。
                if (now.toLocalTime().isAfter(w[2].plusHours(2))) {
                    stale.add(id);
                } else if (now.toLocalTime().isAfter(w[0])) {
                    prepare.computeIfAbsent(type, k -> new ArrayList<>()).add(id);
                }
            } else if (status == 1 && now.toLocalTime().isAfter(w[1])) {
                deliver.computeIfAbsent(type, k -> new ArrayList<>()).add(id);
            } else if (status == 2 && now.toLocalTime().isAfter(w[2])) {
                sign.computeIfAbsent(type, k -> new ArrayList<>()).add(id);
            }
        }

        int advanced = 0;
        for (Map.Entry<Integer, List<Long>> e : prepare.entrySet()) {
            List<Long> ids = cap(e.getValue(), budget - advanced);
            if (ids.isEmpty()) {
                continue;
            }
            Act a = actor.mealStatus(nutri.token(), ids, 1, DISH.getOrDefault(dietCodeOfId(meals, ids.get(0)), "标准餐"), null);
            advanced += ids.size();
            if (a.ok()) {
                bump("mealsPrepared", ids.size());
                push(actRow(a, null, "配餐 " + ids.size() + " 份"));
            } else if (!cooling("MEAL_1@" + e.getKey())) {
                push(actRow(a, null, "配餐失败：" + a.message()));
            }
        }
        for (Map.Entry<Integer, List<Long>> e : deliver.entrySet()) {
            List<Long> ids = cap(e.getValue(), budget - advanced);
            if (ids.isEmpty()) {
                continue;
            }
            Act a = actor.mealStatus(nutri.token(), ids, 2, null, null);
            advanced += ids.size();
            if (a.ok()) {
                bump("mealsDelivered", ids.size());
                push(actRow(a, null, "配送出仓 " + ids.size() + " 份"));
            } else if (!cooling("MEAL_2@" + e.getKey())) {
                push(actRow(a, null, "配送失败：" + a.message()));
            }
        }
        for (Map.Entry<Integer, List<Long>> e : sign.entrySet()) {
            List<Long> ids = cap(e.getValue(), budget - advanced);
            if (ids.isEmpty()) {
                continue;
            }
            Act a = actor.mealStatus(nutri.token(), ids, 3, null, "病区护士");
            advanced += ids.size();
            if (a.ok()) {
                bump("mealsSigned", ids.size());
                push(actRow(a, null, "病区签收 " + ids.size() + " 份"));
            } else if (!cooling("MEAL_3@" + e.getKey())) {
                push(actRow(a, null, "签收失败：" + a.message()));
            }
        }
        if (!stale.isEmpty()) {
            Act a = actor.mealStatus(nutri.token(), stale, 4, null, null);
            if (a.ok()) {
                bump("mealsCancelled", stale.size());
                push(actRow(a, null, "已过餐次取消 " + stale.size() + " 份"));
            }
        }
        out.put("advanced", advanced);
        return out;
    }

    // ── 营养指标 ────────────────────────────────────────────

    private void sweepStats(RoleSession nutri, List<Map<String, Object>> actions) {
        LocalDate today = LocalDate.now();
        if (lastStatsDate != null && lastStatsDate.equals(today)) {
            return;
        }
        if (LocalDateTime.now().getHour() < cfg().getStatsHour()) {
            return;
        }
        String month = today.format(DateTimeFormatter.ofPattern("yyyy-MM"));
        Act a1 = actor.generateStats(nutri.token(), month, 1);
        Act a2 = actor.generateStats(nutri.token(), month, 2);
        if (a1.ok() || a2.ok()) {
            lastStatsDate = today;
            bump("statsRuns");
            push(actRow(a1, null, month + " 营养指标：全院 " + (a1.ok() ? "已生成" : "失败")
                    + "，分科室 " + (a2.ok() ? "已生成" : "失败")));
        } else if (!cooling("STATS@0")) {
            push(actRow(a1, null, "营养指标生成失败：" + a1.message()));
        }
    }

    // ── 双向转诊 ────────────────────────────────────────────

    private Map<String, Object> sweepReferrals(RolePool pool, List<WardContext> patients,
                                               List<Map<String, Object>> actions) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", cfg().isReferralEnabled());
        if (!cfg().isReferralEnabled()) {
            return out;
        }
        RoleSession opd = pool.one("outpatient");
        if (opd == null) {
            out.put("skipped", "缺门诊办岗位（accounts.yaml 的 outpatient / 10035，转诊登记只授给它）");
            return out;
        }

        // 待确认 → 确认 / 取消；已确认 → 完成。
        // 只动 12 小时内的单：库里还躺着几个月前没人处理的历史转诊单，
        // 那些是存量造数，不该被仿真器「代为」确认——确认人、确认时间都会失真。
        List<JsonNode> pending = quiet(() -> actor.referralList(opd.token(), 0));
        for (JsonNode r : pending) {
            long id = r.path("referralId").asLong(0);
            String at = r.path("referralTime").asText("");
            LocalDateTime createdAt = parseTs(at);
            if (id <= 0 || createdAt == null || !isRecent(createdAt, 12)
                    || createdAt.plusMinutes(cfg().getReferralAuditMinutes()).isAfter(LocalDateTime.now())) {
                continue;
            }
            if (SimRand.r().nextDouble() < cfg().getReferralCancelRatio()) {
                Act a = actor.referralCancel(opd.token(), id, "家属放弃转诊，继续在本院治疗");
                if (a.ok()) {
                    bump("referralsCancelled");
                    push(actRow(a, null, "转诊取消 " + r.path("referralNo").asText("")));
                }
            } else {
                Act a = actor.referralAudit(opd.token(), id, "门诊办已与接收机构联系，同意转诊");
                if (a.ok()) {
                    bump("referralsAudited");
                    push(actRow(a, null, "转诊确认 " + r.path("referralNo").asText("")));
                }
            }
            out.put("audited", true);
            break;
        }

        List<JsonNode> confirmed = quiet(() -> actor.referralList(opd.token(), 1));
        for (JsonNode r : confirmed) {
            long id = r.path("referralId").asLong(0);
            LocalDateTime auditedAt = parseTs(r.path("auditTime").asText(""));
            if (id <= 0 || auditedAt == null || !isRecent(auditedAt, 24)
                    || auditedAt.plusMinutes(cfg().getReferralFinishMinutes()).isAfter(LocalDateTime.now())) {
                continue;
            }
            Act a = actor.referralFinish(opd.token(), id, "患者已在接收机构完成接诊，转诊闭环");
            if (a.ok()) {
                bump("referralsFinished");
                push(actRow(a, null, "转诊完成 " + r.path("referralNo").asText("")));
            }
            out.put("finished", true);
            break;
        }

        // 新开一单：转诊是低频事件，按概率来，且只挑还在院的患者。
        boolean wantNew = SimRand.r().nextDouble() < cfg().getReferralPerRoundRatio();
        if (wantNew && !patients.isEmpty()) {
            WardContext p = patients.get(SimRand.r().nextInt(patients.size()));
            boolean up = SimRand.r().nextDouble() < cfg().getReferralUpRatio();
            String hospital = up
                    ? UP_HOSPITALS[SimRand.r().nextInt(UP_HOSPITALS.length)]
                    : DOWN_HOSPITALS[SimRand.r().nextInt(DOWN_HOSPITALS.length)];
            String reason = up
                    ? "患者诊断「" + p.diagnosisName + "」，本院条件有限，建议转上级医院进一步诊治"
                    : "患者诊断「" + p.diagnosisName + "」，病情稳定，转基层医疗机构继续康复治疗";
            Act a = actor.referralCreate(opd.token(), p.patientId, p.admissionId, p.deptId, hospital,
                    up ? 1 : 2, reason, p.diagnosisName, fakePhone(p.patientId));
            if (a.ok()) {
                bump("referralsCreated");
                push(actRow(a, p, (up ? "上转 " : "下转 ") + hospital));
                out.put("created", true);
            } else if (!cooling("REFERRAL_CREATE@" + p.admissionId)) {
                push(actRow(a, p, "转诊登记失败：" + a.message()));
            }
        }
        return out;
    }

    // ── 住院单对账 ──────────────────────────────────────────

    /** 在院患者：只认住院状态机落库的在途实例，营养科不自造患者。 */
    private List<WardContext> inWardPatients() {
        List<WardContext> out = new ArrayList<>();
        if (persist == null) {
            return out;
        }
        for (SimRunInstance inst : persist.listRunning(WARD_BIZ)) {
            WardContext ctx = parseCtx(inst.getDetailJson());
            if (ctx != null && ctx.admissionId > 0) {
                out.add(ctx);
            }
        }
        return out;
    }

    /** 出院停餐：上一轮还在的住院单这一轮不在了，方案按「患者已出院」停掉。 */
    private void stopForDischarged(RolePool pool, RoleSession nutri, List<WardContext> patients,
                                   List<Map<String, Object>> actions) {
        if (!cfg().isStopOnDischarge()) {
            return;
        }
        Set<Long> current = new LinkedHashSet<>();
        patients.forEach(p -> current.add(p.admissionId));
        Set<Long> gone = new LinkedHashSet<>(seenAdmissions);
        gone.removeAll(current);
        seenAdmissions.clear();
        seenAdmissions.addAll(current);
        for (Long admissionId : gone) {
            List<JsonNode> plans = quiet(() -> actor.planList(nutri.token(), admissionId));
            for (JsonNode plan : plans) {
                if (plan.path("planStatus").asInt(0) != 1) {
                    continue;
                }
                long id = plan.path("id").asLong(0);
                Act a = actor.dietStop(nutri.token(), id, "患者已出院，营养科停餐");
                if (a.ok()) {
                    bump("dietStopped");
                    push(actRow(a, null, "出院停餐 " + plan.path("dietNo").asText("")));
                }
            }
        }
    }

    // ── 只读状态 ────────────────────────────────────────────

    /** 观察台数据：链路在跑什么、今天产了多少、当前在院患者的营养进度。 */
    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        BizSimProperties.Nutrition c = cfg();
        m.put("enabled", c.isEnabled());
        m.put("auto", c.isAuto());
        m.put("tickMinutes", c.getTickMinutes());
        m.put("round", roundNo);
        m.put("lastRoundAt", lastRoundAt == null ? null : lastRoundAt.format(TS));
        m.put("lastNote", lastNote);
        m.put("today", new LinkedHashMap<>(todayCount));

        RolePool pool = journey.pool();
        Map<String, Object> roles = new LinkedHashMap<>();
        if (pool != null) {
            RoleSession nutri = pool.nutritionist();
            roles.put("nutritionist", nutri == null ? null : nutri.realName() + "@" + nutri.deptId());
            RoleSession opd = pool.one("outpatient");
            roles.put("outpatient", opd == null ? null : opd.realName() + "@" + opd.deptId());
        }
        m.put("roles", roles);

        List<Map<String, Object>> patients = new ArrayList<>();
        for (WardContext p : inWardPatients()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("admissionId", p.admissionId);
            row.put("patientName", p.patientName);
            row.put("deptName", p.deptName);
            row.put("bedNo", p.bedNo);
            row.put("diagnosis", p.diagnosisName);
            patients.add(row);
        }
        m.put("patients", patients);

        List<Map<String, Object>> recentRows;
        synchronized (recent) {
            recentRows = new ArrayList<>(recent);
        }
        m.put("recent", recentRows);
        return m;
    }

    // ── 内部工具 ────────────────────────────────────────────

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
            lastMealGenDate = null;
            lastStatsDate = null;
        }
    }

    private void bump(String key) {
        bump(key, 1);
    }

    private void bump(String key, int n) {
        todayCount.merge(key, n, Integer::sum);
    }

    private boolean lastMealGenDate(LocalDate today) {
        return today.equals(lastMealGenDate);
    }

    private void markMealGen(LocalDate today) {
        lastMealGenDate = today;
    }

    private void record(List<Map<String, Object>> actions, Act a, WardContext p, String summary) {
        record(actions, a, p == null ? "" : p.patientName, p == null ? null : p.admissionId, summary);
    }

    /** 不挂在病区实例上的动作（营养科待接收清单）：患者名与住院次直接从单据上取。 */
    private void record(List<Map<String, Object>> actions, Act a, String patientName, Long admissionId,
                        String summary) {
        Map<String, Object> row = actRow(a, patientName, admissionId, summary);
        actions.add(row);
        push(row);
        if (!a.ok()) {
            bump("fails");
            log.debug("营养链路 {} 失败 admission={} http={} code={} msg={}",
                    a.step(), admissionId == null ? "" : admissionId, a.httpStatus(), a.bizCode(), a.message());
        }
    }

    private String fail(List<Map<String, Object>> actions, String step, WardContext p,
                        String message, Act a) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("at", LocalDateTime.now().format(TS));
        row.put("step", step);
        row.put("ok", false);
        row.put("summary", message);
        row.put("patient", p == null ? "" : p.patientName);
        row.put("admissionId", p == null ? null : p.admissionId);
        actions.add(row);
        push(row);
        bump("fails");
        return null;
    }

    private Map<String, Object> actRow(Act a, WardContext p, String summary) {
        return actRow(a, p == null ? "" : p.patientName, p == null ? null : p.admissionId, summary);
    }

    private Map<String, Object> actRow(Act a, String patientName, Long admissionId, String summary) {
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

    /** 同一处报错的冷却：15 分钟内不再重复刷同一条失败。 */
    private boolean cooling(String key) {
        LocalDateTime until = cooldown.get(key);
        LocalDateTime now = LocalDateTime.now();
        if (until != null && until.isAfter(now)) {
            return true;
        }
        cooldown.put(key, now.plusMinutes(Math.max(1, cfg().getCooldownMinutes())));
        return false;
    }

    private boolean cooled(String key) {
        LocalDateTime until = cooldown.get(key);
        return until != null && until.isAfter(LocalDateTime.now());
    }

    private void markCool(String key) {
        cooldown.put(key, LocalDateTime.now().plusMinutes(Math.max(1, cfg().getCooldownMinutes())));
    }

    private <T> T quiet(java.util.function.Supplier<T> call) {
        try {
            return call.get();
        } catch (Exception e) {
            log.debug("营养链路回读失败：{}", e.getMessage());
            return (T) List.of();
        }
    }

    private WardContext parseCtx(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(json, WardContext.class);
        } catch (Exception e) {
            return null;
        }
    }

    /** 在院停留时长（分钟）：用来判断「方案该不该已经有了」。 */
    private static long minutesInWard(WardContext p) {
        try {
            return java.time.Duration.between(p.admitAt(), LocalDateTime.now()).toMinutes();
        } catch (Exception e) {
            return 0;
        }
    }

    /** 这个时间点是否在最近 N 小时内：存量历史单据不参与本轮推进。 */
    private static boolean isRecent(LocalDateTime at, int hours) {
        return at.isAfter(LocalDateTime.now().minusHours(hours));
    }

    private static LocalDateTime parseTs(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        try {
            return LocalDateTime.parse(s.length() > 19 ? s.substring(0, 19) : s,
                    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        } catch (Exception e) {
            try {
                return LocalDateTime.parse(s.length() > 19 ? s.substring(0, 19) : s,
                        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss"));
            } catch (Exception ignored) {
                return null;
            }
        }
    }

    /**
     * NRS2002 三项打分：疾病严重程度（0-3）+ 营养状态受损（0-3）。
     *
     * <p>年龄分固定 0：服务端会按患者实际年龄兜底校验，人没到 70 岁却打 1 分会被打回。
     */
    private static int[] nrs2002() {
        Random r = SimRand.r();
        int impair = r.nextInt(10) < 4 ? r.nextInt(3) : 0;
        int severity = r.nextInt(10) < 3 ? r.nextInt(2) + 2 : r.nextInt(3);
        return new int[]{impair, severity};
    }

    /**
     * 膳食医嘱怎么开：先看诊断（糖尿病、肾病、痛风各有限制饮食），再看营养风险。
     *
     * <p>临床上膳食医嘱本来就是医生按诊断下、护士按医嘱登记，评分只决定要不要加强营养，
     * 不决定吃什么——所以诊断优先。
     */
    private static String dietCodeOf(WardContext p, int total) {
        String dx = p.diagnosisName == null ? "" : p.diagnosisName;
        if (dx.contains("糖尿") || dx.contains("血糖")) {
            return "DIABETES";
        }
        if (dx.contains("肾") || dx.contains("尿毒症")) {
            return "KIDNEY";
        }
        if (dx.contains("痛风") || dx.contains("高尿酸")) {
            return "GOUT";
        }
        if (dx.contains("心衰") || dx.contains("高血压") || dx.contains("冠")) {
            return "LOW_SALT";
        }
        if (dx.contains("胃") || dx.contains("食管") || dx.contains("术后")) {
            return "SOFT";
        }
        if (total >= 3) {
            return "HIGH_PROTEIN";
        }
        return SimRand.r().nextInt(6) == 0 ? "SOFT" : "NORMAL";
    }

    private static String dietCodeOfId(List<JsonNode> meals, long id) {
        for (JsonNode m : meals) {
            if (m.path("id").asLong(0) == id) {
                return m.path("dietCode").asText("NORMAL");
            }
        }
        return "NORMAL";
    }

    /** 会诊结论：按评分与诊断给一段营养师口吻的意见，不写「建议加强营养」这种空话。 */
    private static String conclusionOf(int total, String diagnosis) {
        if (total >= 5) {
            return "存在重度营养风险，建议口服营养补充（乳清蛋白 20g bid）+ 高蛋白饮食，"
                    + "每周复测 NRS2002 与白蛋白，必要时请营养支持小组评估肠内营养";
        }
        if (total >= 3) {
            return "存在营养风险，建议经口营养补充，每日额外补充乳清蛋白 20g，2 周后复查 NRS2002";
        }
        return "暂未达营养风险，维持现有膳食，出院前复筛一次";
    }

    private static double rnd(double min, double max) {
        return Math.round((SimRand.r().nextDouble(min, max)) * 10) / 10.0;
    }

    private static List<Long> cap(List<Long> ids, int budget) {
        if (budget <= 0) {
            return List.of();
        }
        return ids.size() <= budget ? ids : ids.subList(0, budget);
    }

    private static String fakePhone(long patientId) {
        long tail = Math.abs(patientId) % 100_000_000L;
        return String.format("138%08d", tail);
    }
}
