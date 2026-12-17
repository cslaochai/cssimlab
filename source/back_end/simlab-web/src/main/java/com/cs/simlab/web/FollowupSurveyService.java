package com.cs.simlab.web;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.biz.journey.RolePool;
import com.cs.simlab.biz.journey.RoleSession;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.LongAdder;

/**
 * 出院随访 → 满意度评价闭环。
 *
 * <p>数据源头是 HIS 里按真实出院记录自动生成的随访任务（remark 带 {@code G20-FUV:}）。
 * 每轮做两件事：
 * <ol>
 *   <li><b>随访</b>：用公卫医师岗位（10032，全院）挑几条待随访任务走「开始随访 → 完成随访」。
 *       HIS 在完成随访时自动调用满意度发放，落一条 source_type=1 的发放单。</li>
 *   <li><b>满意度推进</b>：用门诊办岗位（10035）按发放单当前状态推进 —— 待推送的标记已推送，
 *       已推送的按比例回收答卷（少量低分自动转投诉）或标记拒答，刚发放的问卷先静置一会儿。</li>
 * </ol>
 *
 * <p>全部动作只走 HIS 真实接口（不直连业务库），岗位会话从岗位池取，过期前自动重登。
 */
@Component
public class FollowupSurveyService {

    private static final Logger log = LoggerFactory.getLogger(FollowupSurveyService.class);
    private static final DateTimeFormatter HHMM = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final DateTimeFormatter DT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 随访任务里来自真实出院记录的标记（DischargeFollowupTrigger 生成时写入）。 */
    private static final String DISCHARGE_MARK = "G20-FUV:";

    private static final List<String> FOLLOWUP_RESULTS = List.of(
            "电话随访已接通，患者诉恢复良好，无发热、无胸闷，按医嘱继续服药，嘱一周后复诊。",
            "患者出院后一般情况可，切口/病情稳定，已交代用药注意事项与复诊时间。",
            "随访已接通，患者饮食睡眠可，无明显不适，已提醒按时复查。",
            "电话随访：患者按医嘱规律用药，症状较出院时明显缓解，已告知如有不适及时就诊。",
            "随访完成，患者康复情况良好，已做健康宣教并预约复诊。");

    private static final List<String> POSITIVE_COMMENTS = List.of(
            "医生讲解很细致，护士也很耐心。",
            "住院期间照顾得很好，出院时交代得很清楚。",
            "流程顺畅，整体体验不错。",
            "医护人员态度好，换药、检查都很及时。",
            "");

    private static final List<String> NEGATIVE_COMMENTS = List.of(
            "等候时间偏长，检查排队比较久。",
            "病房夜间较吵，休息受影响。",
            "费用明细看不太懂，希望出院时讲得更清楚。",
            "查房时沟通时间比较短，有些问题没来得及问。");

    private static final List<String> REFUSE_REASONS = List.of(
            "患者表示不方便接听，拒绝评价。",
            "多次拨打未接通，标记拒答。",
            "患者认为无需评价，婉拒。");

    private final BizSimProperties props;
    private final JourneyService journey;
    private final JsonHttp http;
    private final Random random;

    private final LongAdder followupDone = new LongAdder();
    private final LongAdder dispatchIssued = new LongAdder();
    private final LongAdder pushed = new LongAdder();
    private final LongAdder recycled = new LongAdder();
    private final LongAdder refused = new LongAdder();
    private final LongAdder failed = new LongAdder();

    /** 单步失败冷却：key = 步骤:单据id，失败后一段时间不再重试。 */
    private final Map<String, Long> coolUntil = new ConcurrentHashMap<>();
    /** 本轮已尝试过的随访任务（成功或业务拒绝都先放过，避免每轮撞同一条）。 */
    private final java.util.Set<Long> triedFollowup = ConcurrentHashMap.newKeySet();
    private final List<Map<String, Object>> recent = new CopyOnWriteArrayList<>();
    private final List<String> failures = new CopyOnWriteArrayList<>();
    /** 模板题目缓存：templateId → items。问卷题目改版后重启进程即可刷新。 */
    private final Map<Long, List<JsonNode>> templateItems = new ConcurrentHashMap<>();

    private final Instant startedAt = Instant.now();
    private volatile LocalDate statDay = LocalDate.now();
    private volatile int followupToday;

    public FollowupSurveyService(BizSimProperties props, JourneyService journey) {
        this.props = props;
        this.journey = journey;
        this.http = new JsonHttp(props.getBaseUrl());
        long seed = props.getSeed() == 0 ? System.nanoTime() : props.getSeed() ^ 0x5F1A9C3DL;
        this.random = new Random(seed);
    }

    // ── 岗位池 ────────────────────────────────────────────

    public boolean poolReady() {
        RolePool pool = poolOrNull();
        return pool != null && !pool.all("followup").isEmpty() && !pool.all("outpatient").isEmpty();
    }

    private RolePool poolOrNull() {
        RolePool pool = journey.pool();
        if (pool == null) {
            try {
                journey.init();
                pool = journey.pool();
            } catch (Exception e) {
                addFailure("-", "初始化岗位", e.getMessage());
                return null;
            }
        }
        return pool;
    }

    // ── 一轮巡检 ────────────────────────────────────────────

    public synchronized Map<String, Object> sweep() {
        BizSimProperties.FollowupSurvey cfg = props.getFollowupSurvey();
        RolePool pool = poolOrNull();
        if (pool == null) {
            return status();
        }
        resetDayIfNeeded();

        RoleSession followupSession = pool.one("followup");
        RoleSession surveySession = pool.one("outpatient");
        if (followupSession != null) {
            followupSession = pool.reloginOrSelf(followupSession, cfg.getTokenRefreshMinutes());
        }
        if (surveySession != null) {
            surveySession = pool.reloginOrSelf(surveySession, cfg.getTokenRefreshMinutes());
        }

        // 先推进已经发放出来的问卷，再消化随访任务（新发的问卷留给后续轮次，不会当轮就收完）
        if (surveySession != null) {
            advanceDispatches(cfg, surveySession);
        } else {
            addFailure("-", "满意度推进", "岗位池缺少门诊办（outpatient）会话");
        }
        if (followupSession != null) {
            consumeFollowupTasks(cfg, followupSession);
        } else {
            addFailure("-", "出院随访", "岗位池缺少随访岗（followup）会话");
        }
        return status();
    }

    // ── 出院随访：开始随访 → 完成随访（自动发满意度问卷）──────────────

    private void consumeFollowupTasks(BizSimProperties.FollowupSurvey cfg, RoleSession session) {
        int remainToday = cfg.getMaxFollowupPerDay() - followupToday;
        int limit = Math.min(Math.max(0, cfg.getMaxFollowupPerRound()), Math.max(0, remainToday));
        if (limit <= 0) {
            return;
        }
        ObjectNode query = http.mapper().createObjectNode();
        query.put("followupStatus", 1);
        query.put("pageNum", 1);
        query.put("pageSize", 30);
        CallResult list = http.post("/charge/followup/listPage", session.token(), query.toString());
        if (list.bizCode() != 200) {
            addFailure(session.realName(), "查待随访任务", list.bizCode() + " " + list.message());
            return;
        }
        List<JsonNode> candidates = new ArrayList<>();
        for (JsonNode n : list.data().path("records")) {
            long id = n.path("id").asLong(0);
            String remark = n.path("remark").asText("");
            String name = n.path("patientName").asText("");
            // 测试夹具名（性别验证/等床验证等）不当作真实出院患者回访，避免把验证数据写进满意度答卷
            boolean fixture = name.contains("验证") || name.contains("测试") || name.contains("演示")
                    || name.contains("夹具") || name.contains("未知") || name.contains("探针")
                    || name.contains("样本") || name.contains("造数") || name.contains("等床")
                    || name.startsWith("[") || name.contains("P46");
            if (id > 0 && !fixture && remark.contains(DISCHARGE_MARK)
                    && !triedFollowup.contains(id) && !cooled("followup:" + id)) {
                candidates.add(n);
            }
        }
        if (candidates.isEmpty()) {
            return;
        }
        Collections.shuffle(candidates, random);
        int done = 0;
        for (JsonNode task : candidates) {
            if (done >= limit) {
                break;
            }
            long id = task.path("id").asLong(0);
            String patientName = task.path("patientName").asText("");
            String deptName = task.path("deptName").asText("");
            triedFollowup.add(id);
            if (triedFollowup.size() > 4000) {
                triedFollowup.clear();
            }

            ObjectNode start = http.mapper().createObjectNode();
            start.put("id", id);
            if (session.employeeId() > 0) {
                start.put("executorId", session.employeeId());
            }
            if (session.realName() != null && !session.realName().isBlank()) {
                start.put("executorName", session.realName());
            }
            CallResult rs = http.post("/charge/followup/startFollowup", session.token(), start.toString());
            if (rs.bizCode() != 200) {
                fail("followup:" + id, session.realName(), "开始随访 " + patientName, rs.bizCode() + " " + rs.message());
                continue;
            }

            ObjectNode complete = http.mapper().createObjectNode();
            complete.put("id", id);
            complete.put("result", FOLLOWUP_RESULTS.get(random.nextInt(FOLLOWUP_RESULTS.size())));
            CallResult rc = http.post("/charge/followup/completeFollowup", session.token(), complete.toString());
            if (rc.bizCode() != 200) {
                fail("followup:" + id, session.realName(), "完成随访 " + patientName, rc.bizCode() + " " + rc.message());
                continue;
            }
            done++;
            followupDone.increment();
            followupToday++;
            dispatchIssued.increment();
            addRecent("followup", session.realName(), id, patientName + " / " + deptName + " 随访完成，已自动发放满意度问卷", true);
            log.info("出院随访完成：任务 {}（{}，{}），HIS 自动发放满意度问卷", id, patientName, deptName);
        }
    }

    // ── 满意度发放推进：待推送 → 已推送 → 回收 / 拒答 ───────────────

    private void advanceDispatches(BizSimProperties.FollowupSurvey cfg, RoleSession session) {
        int answerBudget = Math.max(0, cfg.getMaxAnswerPerRound());
        int pushBudget = Math.max(0, cfg.getMaxPushPerRound());
        int refuseBudget = Math.max(0, cfg.getMaxRefusePerRound());

        List<JsonNode> pending = fetchDispatches(session, 1, cfg.getNewDispatchQuietMinutes());
        List<JsonNode> pushedList = fetchDispatches(session, 2, 0);
        if (pending == null || pushedList == null) {
            return;
        }
        Collections.shuffle(pending, random);
        Collections.shuffle(pushedList, random);

        // 已推送待回收：按比例回收答卷，少量拒答，其余留待后续轮次
        for (JsonNode d : pushedList) {
            if (answerBudget <= 0 && refuseBudget <= 0) {
                break;
            }
            long id = d.path("id").asLong(0);
            if (id <= 0 || cooled("survey:" + id)) {
                continue;
            }
            double roll = random.nextDouble();
            if (roll < 0.05 && refuseBudget > 0) {
                if (markDispatch(session, id, 2, REFUSE_REASONS.get(random.nextInt(REFUSE_REASONS.size())))) {
                    refuseBudget--;
                }
            } else if (roll < 0.93 && answerBudget > 0) {
                if (submitAnswer(cfg, session, d)) {
                    answerBudget--;
                }
            }
        }

        // 待推送：静置过的按比例标记已推送，少量直接拒答，其余继续留待推送
        for (JsonNode d : pending) {
            if (pushBudget <= 0 && refuseBudget <= 0) {
                break;
            }
            long id = d.path("id").asLong(0);
            if (id <= 0 || cooled("survey:" + id)) {
                continue;
            }
            double roll = random.nextDouble();
            if (roll < 0.12 && refuseBudget > 0) {
                if (markDispatch(session, id, 2, REFUSE_REASONS.get(random.nextInt(REFUSE_REASONS.size())))) {
                    refuseBudget--;
                }
            } else if (roll < 0.90 && pushBudget > 0) {
                if (markDispatch(session, id, 1, "短信/微信已推送，等待患者回填")) {
                    pushBudget--;
                }
            }
        }
    }

    private List<JsonNode> fetchDispatches(RoleSession session, int status, int quietMinutes) {
        ObjectNode body = http.mapper().createObjectNode();
        body.put("dispatchStatus", status);
        body.put("pageNum", 1);
        body.put("pageSize", 30);
        CallResult r = http.post("/survey/dispatch/listPage", session.token(), body.toString());
        if (r.bizCode() != 200) {
            addFailure(session.realName(), "查满意度发放单（状态" + status + "）", r.bizCode() + " " + r.message());
            return null;
        }
        List<JsonNode> out = new ArrayList<>();
        LocalDateTime now = LocalDateTime.now();
        for (JsonNode n : r.data().path("records")) {
            long id = n.path("id").asLong(0);
            if (id <= 0) {
                continue;
            }
            if (quietMinutes > 0) {
                LocalDateTime created = parseTime(n.path("createTime").asText(""));
                if (created != null && created.isAfter(now.minusMinutes(quietMinutes))) {
                    continue;
                }
            }
            out.add(n);
        }
        return out;
    }

    private boolean markDispatch(RoleSession session, long id, int action, String remark) {
        ObjectNode body = http.mapper().createObjectNode();
        body.put("id", id);
        body.put("action", action);
        body.put("remark", remark);
        CallResult r = http.post("/survey/dispatch/mark", session.token(), body.toString());
        if (r.bizCode() != 200) {
            fail("survey:" + id, session.realName(), action == 1 ? "标记已推送" : "标记拒答",
                    r.bizCode() + " " + r.message());
            return false;
        }
        if (action == 1) {
            pushed.increment();
        } else {
            refused.increment();
        }
        addRecent(action == 1 ? "push" : "refuse", session.realName(), id, remark, true);
        log.info("满意度发放单 {}：{}（{}）", id, action == 1 ? "已标记推送" : "已标记拒答", session.realName());
        return true;
    }

    private boolean submitAnswer(BizSimProperties.FollowupSurvey cfg, RoleSession session, JsonNode dispatch) {
        long dispatchId = dispatch.path("id").asLong(0);
        long templateId = dispatch.path("templateId").asLong(0);
        if (dispatchId <= 0 || templateId <= 0) {
            return false;
        }
        List<JsonNode> items = loadTemplateItems(session, templateId);
        if (items == null || items.isEmpty()) {
            fail("survey:" + dispatchId, session.realName(), "查问卷题目", "模板 " + templateId + " 无题目");
            return false;
        }
        boolean lowScore = random.nextDouble() < cfg.getLowScoreRatio();
        String patientName = dispatch.path("patientName").asText("");

        ObjectNode body = http.mapper().createObjectNode();
        body.put("dispatchId", dispatchId);
        body.put("fillSource", 2);
        body.put("anonymousFlag", 0);
        if (lowScore) {
            body.put("commentText", NEGATIVE_COMMENTS.get(random.nextInt(NEGATIVE_COMMENTS.size())));
        } else {
            String c = POSITIVE_COMMENTS.get(random.nextInt(POSITIVE_COMMENTS.size()));
            if (!c.isBlank()) {
                body.put("commentText", c);
            }
        }
        ArrayNode arr = body.putArray("items");
        for (JsonNode item : items) {
            long itemId = item.path("id").asLong(0);
            int type = item.path("questionType").asInt(0);
            int required = item.path("required").asInt(0);
            if (itemId <= 0) {
                continue;
            }
            ObjectNode one = arr.addObject();
            one.put("itemId", itemId);
            if (type == 1) {
                // 量表题 1-5
                one.put("score", scaleScore(lowScore));
            } else if (type == 4) {
                // NPS 推荐度 0-10
                if (required == 1 || random.nextDouble() < 0.8) {
                    one.put("score", npsScore(lowScore));
                } else {
                    arr.remove(arr.size() - 1);
                }
            } else if (type == 5) {
                // 开放文本
                if (required == 1 || random.nextDouble() < 0.35) {
                    String txt = lowScore
                            ? NEGATIVE_COMMENTS.get(random.nextInt(NEGATIVE_COMMENTS.size()))
                            : POSITIVE_COMMENTS.get(random.nextInt(POSITIVE_COMMENTS.size() - 1));
                    one.put("textValue", txt);
                } else {
                    arr.remove(arr.size() - 1);
                }
            } else if (type == 2 || type == 3) {
                if (required == 1 || random.nextDouble() < 0.6) {
                    one.put("optionLabel", lowScore ? "一般" : "满意");
                } else {
                    arr.remove(arr.size() - 1);
                }
            } else {
                arr.remove(arr.size() - 1);
            }
        }

        CallResult r = http.post("/survey/answer/submit", session.token(), body.toString());
        if (r.bizCode() != 200) {
            fail("survey:" + dispatchId, session.realName(), "回收答卷 " + patientName, r.bizCode() + " " + r.message());
            return false;
        }
        recycled.increment();
        addRecent("answer", session.realName(), dispatchId,
                patientName + " 答卷已回收" + (lowScore ? "（低分，已转投诉）" : ""), true);
        log.info("满意度答卷已回收：发放单 {}（{}，{}分）", dispatchId, patientName, lowScore ? "低" : "常规");
        return true;
    }

    private List<JsonNode> loadTemplateItems(RoleSession session, long templateId) {
        List<JsonNode> cached = templateItems.get(templateId);
        if (cached != null) {
            return cached;
        }
        CallResult r = http.get("/survey/template/getDetailById?id=" + templateId, session.token());
        if (r.bizCode() != 200) {
            addFailure(session.realName(), "查问卷模板 " + templateId, r.bizCode() + " " + r.message());
            return null;
        }
        List<JsonNode> out = new ArrayList<>();
        for (JsonNode n : r.data().path("items")) {
            out.add(n);
        }
        templateItems.put(templateId, out);
        return out;
    }

    private int scaleScore(boolean low) {
        double r = random.nextDouble();
        if (low) {
            if (r < 0.28) return 1;
            if (r < 0.58) return 2;
            if (r < 0.86) return 3;
            if (r < 0.97) return 4;
            return 5;
        }
        if (r < 0.01) return 1;
        if (r < 0.04) return 2;
        if (r < 0.11) return 3;
        if (r < 0.43) return 4;
        return 5;
    }

    private int npsScore(boolean low) {
        if (low) {
            return 2 + random.nextInt(5); // 2~6
        }
        int r = random.nextInt(10);
        if (r < 3) return 8;
        if (r < 6) return 9;
        return 10;
    }

    // ── 辅助 ────────────────────────────────────────────

    private boolean cooled(String key) {
        Long until = coolUntil.get(key);
        return until != null && System.currentTimeMillis() < until;
    }

    private void fail(String key, String who, String step, String message) {
        failed.increment();
        int cooldown = Math.max(1, props.getFollowupSurvey().getCooldownMinutes());
        coolUntil.put(key, System.currentTimeMillis() + cooldown * 60_000L);
        if (coolUntil.size() > 2000) {
            coolUntil.clear();
        }
        addFailure(who, step, message);
        addRecent("fail", who, 0, step + "：" + message, false);
        log.warn("随访满意度闭环失败（{} / {}）：{}", who, step, message);
    }

    private void addRecent(String kind, String actor, long id, String detail, boolean ok) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("at", HHMM.format(LocalTime.now()));
        m.put("kind", kind);
        m.put("actor", actor);
        m.put("id", id);
        m.put("ok", ok);
        m.put("detail", detail);
        recent.add(0, m);
        while (recent.size() > 40) {
            recent.remove(recent.size() - 1);
        }
    }

    private void addFailure(String who, String step, String message) {
        String line = HHMM.format(LocalTime.now()) + " " + who + " " + step + "：" + message;
        failures.add(0, line);
        while (failures.size() > 30) {
            failures.remove(failures.size() - 1);
        }
    }

    private void resetDayIfNeeded() {
        LocalDate today = LocalDate.now();
        if (!today.equals(statDay)) {
            statDay = today;
            followupToday = 0;
        }
    }

    private static LocalDateTime parseTime(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        try {
            return LocalDateTime.parse(s.trim(), DT);
        } catch (Exception e) {
            return null;
        }
    }

    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        BizSimProperties.FollowupSurvey cfg = props.getFollowupSurvey();
        m.put("enabled", cfg.isEnabled());
        m.put("auto", cfg.isAuto());
        m.put("tickMinutes", cfg.getTickMinutes());
        m.put("uptimeSec", Duration.between(startedAt, Instant.now()).getSeconds());
        m.put("followupToday", followupToday);
        m.put("maxFollowupPerDay", cfg.getMaxFollowupPerDay());
        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("followupDone", followupDone.sum());
        metrics.put("dispatchIssued", dispatchIssued.sum());
        metrics.put("pushed", pushed.sum());
        metrics.put("recycled", recycled.sum());
        metrics.put("refused", refused.sum());
        metrics.put("failed", failed.sum());
        m.put("metrics", metrics);
        m.put("poolReady", poolReady());
        m.put("recent", List.copyOf(recent));
        m.put("failures", List.copyOf(failures));
        return m;
    }
}