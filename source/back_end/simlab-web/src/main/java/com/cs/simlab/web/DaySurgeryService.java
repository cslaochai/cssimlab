package com.cs.simlab.web;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.biz.journey.DaySurgeryActor;
import com.cs.simlab.biz.journey.DaySurgeryActor.Act;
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
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 日间手术链路状态机（Java 侧常驻仿真，不依赖 tools 目录任何脚本）。
 *
 * <p>链路：预约登记（待评估）→ 术前评估（评估通过）→ 手术安排（已安排）→ 完成手术（术后观察）
 * → 离院（已出院）→ 24h 随访。每轮巡检回读 HIS 的在办单/待随访单，按单据自己的时间字段
 * 判断是否到点，再用对应的真实岗位账号调 HIS 接口推下一步：
 * 开单/评估/安排/完成用本科室医师会话（10013），离院/随访用本科室病区护理会话（10014/10021）。
 * 系统管理员会话只用于读取患者候选，不参与任何写操作。
 *
 * <p>所有状态以 HIS 为准，仿真侧只保留最近动作环形缓冲和当日计数供只读观察台展示；
 * 重启后回读 HIS 单据继续推进，不会把半截单丢在中间态。
 */
@Service
public class DaySurgeryService {

    private static final Logger log = LoggerFactory.getLogger(DaySurgeryService.class);

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter D = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    /** DaySurgeryStatusEnum 码值。 */
    private static final int ST_WAIT_EVAL = 1;
    private static final int ST_EVAL_PASSED = 2;
    private static final int ST_ARRANGED = 3;
    private static final int ST_OBSERVING = 4;
    private static final int ST_DISCHARGED = 5;
    private static final int ST_TRANSFERRED = 7;

    private static final int SCAN_PAGE_SIZE = 100;
    private static final int RECENT_LIMIT = 120;
    private static final int TOKEN_REFRESH_MINUTES = 20;

    private final BizSimProperties props;
    private final JourneyService journey;
    private final DaySurgeryActor actor;
    private final Random rnd;

    /** 单步失败冷却：键 = 动作@单据ID（或 dept:科室），避免每轮撞同一个报错。 */
    private final Map<String, LocalDateTime> cooldown = new ConcurrentHashMap<>();
    /** 最近动作环形缓冲，供只读观察台 /api/sim/day-surgery/status 查看。 */
    private final Deque<Map<String, Object>> recent = new ArrayDeque<>();
    private final Map<String, Integer> todayCount = new LinkedHashMap<>();
    private final Map<Long, Integer> todayCreatedByDept = new ConcurrentHashMap<>();
    /** 本轮已用/最近用过的患者，避免同一位患者连续多轮重复开单。 */
    private final Set<Long> usedPatients = ConcurrentHashMap.newKeySet();
    /** 科室 → 当日启用的准入术式缓存（一天拉一次，目录变更次日或重启后生效）。 */
    private final Map<Long, List<JsonNode>> itemCache = new ConcurrentHashMap<>();
    private volatile LocalDate itemCacheDay = LocalDate.now();

    private LocalDate counterDate = LocalDate.now();
    private LocalDateTime lastRoundAt;
    private String lastNote = "";
    private volatile String lastPatientLoad = "";
    private int roundNo;

    public DaySurgeryService(BizSimProperties props, JourneyService journey) {
        this.props = props;
        this.journey = journey;
        this.actor = new DaySurgeryActor(new JsonHttp(props.getBaseUrl()));
        long seed = props.getSeed();
        this.rnd = new Random(seed == 0 ? System.currentTimeMillis() : seed + 7919L);
    }

    private BizSimProperties.DaySurgery cfg() {
        return props.getDaySurgery();
    }

    // ── 主循环 ──────────────────────────────────────────────

    /** 跑一轮：先推进各科室在办/待随访单，再按日配额补开新登记单。 */
    public synchronized Map<String, Object> sweep() {
        Map<String, Object> out = new LinkedHashMap<>();
        BizSimProperties.DaySurgery c = cfg();
        lastRoundAt = LocalDateTime.now();
        roundNo++;
        resetDailyCounters();

        if (!c.isEnabled()) {
            out.put("skipped", "日间手术链路已关闭（cs-sim.day-surgery.enabled=false）");
            lastNote = "已关闭";
            return out;
        }
        RolePool pool = ensurePool();
        if (pool == null) {
            out.put("skipped", "岗位池未就绪（HIS 未登录成功）");
            lastNote = "岗位池未就绪";
            return out;
        }

        List<Long> depts = c.getDeptIds();
        if (depts == null || depts.isEmpty()) {
            out.put("skipped", "未配置参与科室（cs-sim.day-surgery.dept-ids）");
            lastNote = "未配置科室";
            return out;
        }

        List<Map<String, Object>> actions = new ArrayList<>();
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String k : List.of("applied", "evaluated", "arranged", "finished", "discharged", "followed", "canceled")) {
            counts.put(k, 0);
        }
        List<String> missingRoles = new ArrayList<>();
        Map<Long, Integer> itemCounts = new LinkedHashMap<>();
        Set<Long> busyPatients = new HashSet<>();
        int budgetNew = Math.max(0, c.getMaxNewPerRound());

        // 读取患者候选只需要登录态，用管理员只读会话；写操作一律走医生/护士岗位。
        RoleSession reader = pool.one("admin");
        if (reader != null) {
            reader = pool.reloginOrSelf(reader, TOKEN_REFRESH_MINUTES);
        }
        List<JsonNode> patientPool = reader == null ? List.of() : loadPatients(reader);
        if (patientPool.isEmpty()) {
            for (Long deptId : depts) {
                RoleSession d = pool.loginDoctorForDept(deptId);
                if (d != null) {
                    d = pool.reloginOrSelf(d, TOKEN_REFRESH_MINUTES);
                    patientPool = loadPatients(d);
                    if (!patientPool.isEmpty()) {
                        break;
                    }
                }
            }
        }

        // 从 roundNo 轮转起始科室，保证新开单均摊到各科而不是全落第一个科。
        int start = Math.floorMod(roundNo - 1, depts.size());
        for (int i = 0; i < depts.size(); i++) {
            long deptId = depts.get((start + i) % depts.size());
            RoleSession doctor = pool.loginDoctorForDept(deptId);
            if (doctor == null) {
                missingRoles.add("doctor@" + deptId);
                continue;
            }
            RoleSession nurse = pool.wardNurseFor(deptId);
            doctor = pool.reloginOrSelf(doctor, TOKEN_REFRESH_MINUTES);
            if (nurse != null) {
                nurse = pool.reloginOrSelf(nurse, TOKEN_REFRESH_MINUTES);
            } else {
                missingRoles.add("nurse@" + deptId);
            }

            List<JsonNode> open = new ArrayList<>();
            List<JsonNode> followable = new ArrayList<>();
            loadRecords(actor.listOpen(doctor.token(), SCAN_PAGE_SIZE), open, "open@" + deptId, actions);
            loadRecords(actor.listByStatus(doctor.token(), ST_DISCHARGED, SCAN_PAGE_SIZE), followable, "discharged@" + deptId, actions);
            loadRecords(actor.listByStatus(doctor.token(), ST_TRANSFERRED, SCAN_PAGE_SIZE), followable, "transferred@" + deptId, actions);
            for (JsonNode n : open) {
                long pid = n.path("patientId").asLong(0);
                if (pid > 0) {
                    busyPatients.add(pid);
                }
            }

            // 在办单：同一个科室的医师会话推进状态机
            for (JsonNode n : open) {
                long id = n.path("id").asLong(0);
                int st = n.path("status").asInt(0);
                if (id <= 0) {
                    continue;
                }
                if (st == ST_WAIT_EVAL) {
                    advanceWaitEval(c, deptId, doctor, n, counts, actions);
                } else if (st == ST_EVAL_PASSED) {
                    advanceEvalPassed(c, deptId, doctor, n, counts, actions);
                } else if (st == ST_ARRANGED) {
                    advanceArranged(c, deptId, doctor, n, counts, actions);
                } else if (st == ST_OBSERVING) {
                    advanceObserving(c, deptId, nurse, n, counts, actions);
                }
            }

            // 已出院/已转住院未随访：本科室护理会话登记随访
            for (JsonNode n : followable) {
                int fc = n.path("followCount").asInt(0);
                if (fc > 0) {
                    continue;
                }
                advanceFollow(c, deptId, nurse, n, counts, actions);
            }

            // 新登记：每个科室按日配额和同时在办上限滚动补单
            if (budgetNew > 0 && !patientPool.isEmpty()) {
                int today = todayCreatedByDept.getOrDefault(deptId, 0);
                if (today < c.getMaxNewPerDay() && open.size() < c.getMaxOpenPerDept()) {
                    List<JsonNode> items = itemsFor(deptId, doctor);
                    itemCounts.put(deptId, items.size());
                    if (!items.isEmpty()) {
                        JsonNode pat = pickPatient(patientPool, busyPatients);
                        if (pat != null) {
                            if (createApply(c, deptId, doctor, items, pat, counts, actions)) {
                                budgetNew--;
                                todayCreatedByDept.merge(deptId, 1, Integer::sum);
                                long pid = pat.path("id").asLong(0);
                                if (pid > 0) {
                                    busyPatients.add(pid);
                                    usedPatients.add(pid);
                                }
                            }
                        } else {
                            lastNote = "患者候选不足或均已在办";
                        }
                    }
                }
            }
        }

        counts.forEach((k, v) -> todayCount.merge(k, v, Integer::sum));

        out.put("round", roundNo);
        out.put("at", lastRoundAt.format(TS));
        out.putAll(counts);
        out.put("actions", actions);
        out.put("patientCandidates", patientPool.size());
        out.put("patientLoad", lastPatientLoad);
        out.put("itemCounts", itemCounts);
        out.put("missingRoles", missingRoles);
        if (!actions.isEmpty()) {
            Act last = null;
            for (int i = actions.size() - 1; i >= 0; i--) {
                if (Boolean.TRUE.equals(actions.get(i).get("ok"))) {
                    lastNote = String.valueOf(actions.get(i).get("step")) + "：" + actions.get(i).get("message");
                    break;
                }
            }
        }
        return out;
    }

    private void loadRecords(CallResult r, List<JsonNode> target, String tag, List<Map<String, Object>> actions) {
        if (r.httpStatus() == 200 && r.bizCode() == 200 && r.data() != null) {
            JsonNode records = r.data().path("records");
            if (records.isArray()) {
                records.forEach(target::add);
            }
            return;
        }
        Map<String, Object> a = actionRow(tag, false, 0, null, "#" + r.httpStatus() + " code=" + r.bizCode(), r.message());
        pushRecent(a);
        actions.add(a);
    }

    // ── 状态推进 ──────────────────────────────────────────────

    private void advanceWaitEval(BizSimProperties.DaySurgery c, long deptId, RoleSession doctor, JsonNode n,
                                 Map<String, Integer> counts, List<Map<String, Object>> actions) {
        long id = n.path("id").asLong();
        LocalDateTime create = timeOf(n, "createTime");
        if (create != null && LocalDateTime.now().isBefore(create.plusMinutes(Math.max(0, c.getEvalDwellMinutes())))) {
            return;
        }
        String key = "eval@" + id;
        if (inCooldown(key)) {
            return;
        }
        // 已评估不通过仍在待评估：下一轮优先重评通过，避免同一单每轮都随机
        Integer prevEval = n.hasNonNull("evalResult") ? n.path("evalResult").asInt() : null;
        boolean fail = prevEval == null && rnd.nextDouble() < c.getEvalFailRatio();
        if (!fail && prevEval == null && rnd.nextDouble() < c.getCancelRatio()) {
            Act act = actor.cancel(doctor.token(), id, "患者临时有事，改期手术");
            record("canceled", "DAY_SURGERY_CANCEL", deptId, n, doctor, act, counts, actions);
            return;
        }
        String remark = fail
                ? "术前检查提示麻醉风险偏高，暂缓手术，待复查后复评"
                : "心肺功能可耐受，凝血及感染筛查无禁忌，准予日间手术";
        Act act = actor.evaluate(doctor.token(), id, fail ? 0 : 1, remark);
        record(fail ? null : "evaluated", "DAY_SURGERY_EVALUATE", deptId, n, doctor, act, counts, actions);
    }

    private void advanceEvalPassed(BizSimProperties.DaySurgery c, long deptId, RoleSession doctor, JsonNode n,
                                   Map<String, Integer> counts, List<Map<String, Object>> actions) {
        long id = n.path("id").asLong();
        LocalDateTime evalAt = timeOf(n, "evalTime");
        if (evalAt != null && LocalDateTime.now().isBefore(evalAt.plusMinutes(Math.max(0, c.getArrangeDwellMinutes())))) {
            return;
        }
        String key = "arrange@" + id;
        if (inCooldown(key)) {
            return;
        }
        LocalDateTime now = LocalDateTime.now().withSecond(0).withNano(0);
        LocalDateTime target = null;
        LocalDate plan = dateOf(n, "planSurgeryDate");
        if (plan != null) {
            int hour = 8 + (int) (id % 6);
            int minute = (int) ((id % 4) * 15);
            target = plan.atTime(hour, minute);
        }
        // 至少保留 10 分钟「已安排」可见窗口，避免排台后同轮直接完成
        LocalDateTime surgeryTime = (target == null || target.isBefore(now.plusMinutes(10)))
                ? now.plusMinutes(10) : target;
        int anes = (int) (id % 2 == 0 ? 1 : 2);
        String room = "日间手术室" + (1 + (int) (id % 3));
        int seq = 1 + (int) (id % 5);
        Act act = actor.arrange(doctor.token(), id, surgeryTime.format(TS), room, seq, anes, doctor.realName());
        record("arranged", "DAY_SURGERY_ARRANGE", deptId, n, doctor, act, counts, actions);
    }

    private void advanceArranged(BizSimProperties.DaySurgery c, long deptId, RoleSession doctor, JsonNode n,
                                 Map<String, Integer> counts, List<Map<String, Object>> actions) {
        long id = n.path("id").asLong();
        LocalDateTime st = timeOf(n, "surgeryTime");
        if (st == null) {
            return;
        }
        int span = Math.max(c.getSurgeryMinMinutes(), c.getSurgeryMaxMinutes());
        int dur = c.getSurgeryMinMinutes() + (int) ((c.getSurgeryMaxMinutes() - c.getSurgeryMinMinutes() + 1) * 0.5
                + (id % 3) * 10);
        dur = Math.min(Math.max(dur, c.getSurgeryMinMinutes()), span);
        LocalDateTime end = st.plusMinutes(dur);
        if (LocalDateTime.now().isBefore(end)) {
            return;
        }
        String key = "finish@" + id;
        if (inCooldown(key)) {
            return;
        }
        Act act = actor.finish(doctor.token(), id, end.format(TS));
        record("finished", "DAY_SURGERY_FINISH", deptId, n, doctor, act, counts, actions);
    }

    private void advanceObserving(BizSimProperties.DaySurgery c, long deptId, RoleSession nurse, JsonNode n,
                                  Map<String, Integer> counts, List<Map<String, Object>> actions) {
        if (nurse == null) {
            return;
        }
        long id = n.path("id").asLong();
        LocalDateTime end = timeOf(n, "surgeryEndTime");
        if (end == null) {
            return;
        }
        if (LocalDateTime.now().isBefore(end.plusMinutes(Math.max(0, c.getObserveMinutes())))) {
            return;
        }
        String key = "discharge@" + id;
        if (inCooldown(key)) {
            return;
        }
        boolean readmit = rnd.nextDouble() < c.getReadmitRatio();
        String remark = readmit
                ? "术后出现发热伴切口渗液，非计划再入院治疗"
                : "生命体征平稳，切口干燥，交代注意事项后离院";
        Act act = actor.discharge(nurse.token(), id, readmit ? 3 : 1, LocalDateTime.now().format(TS), remark);
        record("discharged", "DAY_SURGERY_DISCHARGE", deptId, n, nurse, act, counts, actions);
    }

    private void advanceFollow(BizSimProperties.DaySurgery c, long deptId, RoleSession nurse, JsonNode n,
                               Map<String, Integer> counts, List<Map<String, Object>> actions) {
        if (nurse == null) {
            return;
        }
        long id = n.path("id").asLong();
        LocalDateTime dis = timeOf(n, "dischargeTime");
        if (dis != null && LocalDateTime.now().isBefore(dis.plusMinutes(Math.max(0, c.getFollowDelayMinutes())))) {
            return;
        }
        String key = "follow@" + id;
        if (inCooldown(key)) {
            return;
        }
        boolean unwell = rnd.nextDouble() < 0.12;
        int result = unwell ? 2 : 1;
        String content = unwell
                ? "术后 24 小时电话随访，切口轻度红肿伴疼痛，已指导门诊复诊"
                : "术后 24 小时电话随访，无发热、无出血，进食及活动正常";
        Act act = actor.follow(nurse.token(), id, 1, result, content);
        record("followed", "DAY_SURGERY_FOLLOW", deptId, n, nurse, act, counts, actions);
    }

    // ── 新登记 ──────────────────────────────────────────────

    private boolean createApply(BizSimProperties.DaySurgery c, long deptId, RoleSession doctor,
                                List<JsonNode> items, JsonNode patient,
                                Map<String, Integer> counts, List<Map<String, Object>> actions) {
        long deptKey = deptId;
        if (inCooldown("apply@" + deptKey)) {
            return false;
        }
        long patientId = patient.path("id").asLong(0);
        if (patientId <= 0) {
            return false;
        }
        JsonNode item = items.get(rnd.nextInt(items.size()));
        long itemId = item.path("id").asLong(0);
        if (itemId <= 0) {
            return false;
        }
        LocalDate planDate = LocalDate.now().plusDays(1 + rnd.nextInt(3));
        Act act = actor.apply(doctor.token(), itemId, patientId, deptId, doctor.employeeId(),
                planDate.format(D), "日间手术预约登记");
        Map<String, Object> row = record("applied", "DAY_SURGERY_APPLY", deptId, null, doctor, act, counts, actions);
        row.put("patient", patient.path("patientName").asText(""));
        row.put("item", item.path("itemName").asText(""));
        if (!act.ok()) {
            markCooldown("apply@" + deptKey);
        }
        return act.ok();
    }

    private List<JsonNode> itemsFor(long deptId, RoleSession doctor) {
        LocalDate today = LocalDate.now();
        if (!today.equals(itemCacheDay)) {
            itemCache.clear();
            itemCacheDay = today;
        }
        List<JsonNode> cached = itemCache.get(deptId);
        if (cached != null) {
            return cached;
        }
        List<JsonNode> list = new ArrayList<>();
        CallResult r = actor.items(doctor.token());
        if (r.httpStatus() == 200 && r.bizCode() == 200 && r.data() != null && r.data().isArray()) {
            r.data().forEach(n -> {
                long d = n.path("deptId").asLong(0);
                if ((d == 0 || d == deptId) && n.path("status").asInt(1) == 1) {
                    list.add(n);
                }
            });
        } else {
            log.debug("日间手术术式目录读取失败 dept={}：{}", deptId, r.message());
        }
        if (!list.isEmpty()) {
            itemCache.put(deptId, list);
        }
        return list;
    }

    private List<JsonNode> loadPatients(RoleSession s) {
        CallResult r = actor.patients(s.token(), 1, SCAN_PAGE_SIZE);
        List<JsonNode> list = new ArrayList<>();
        int raw = 0;
        int ageOut = 0;
        if (r.httpStatus() == 200 && r.bizCode() == 200 && r.data() != null) {
            JsonNode records = r.data().path("records");
            if (records.isArray()) {
                raw = records.size();
                for (JsonNode n : records) {
                    int age = n.path("age").asInt(0);
                    int status = n.path("status").asInt(1);
                    if (age >= 18 && age <= 75 && status == 1) {
                        list.add(n);
                    } else {
                        ageOut++;
                    }
                }
            }
        }
        lastPatientLoad = "http=" + r.httpStatus() + " code=" + r.bizCode() + " raw=" + raw + " accepted=" + list.size()
                + " filtered=" + ageOut + " msg=" + r.message();
        return list;
    }

    private JsonNode pickPatient(List<JsonNode> pool, Set<Long> busy) {
        List<JsonNode> candidates = new ArrayList<>();
        for (JsonNode p : pool) {
            long id = p.path("id").asLong(0);
            if (id > 0 && !busy.contains(id) && !usedPatients.contains(id)) {
                candidates.add(p);
            }
        }
        if (candidates.isEmpty()) {
            // 候选都曾用过：只避开在办患者，允许从历史患者里再抽
            for (JsonNode p : pool) {
                long id = p.path("id").asLong(0);
                if (id > 0 && !busy.contains(id)) {
                    candidates.add(p);
                }
            }
        }
        if (candidates.isEmpty()) {
            return null;
        }
        return candidates.get(rnd.nextInt(candidates.size()));
    }

    // ── 留痕与观察 ──────────────────────────────────────────────

    private Map<String, Object> record(String countKey, String step, long deptId, JsonNode n, RoleSession by,
                                       Act act, Map<String, Integer> counts, List<Map<String, Object>> actions) {
        long id = n == null ? 0 : n.path("id").asLong(0);
        String cdKey = coolPrefix(step) + "@" + id;
        if (act.ok()) {
            if (countKey != null) {
                counts.merge(countKey, 1, Integer::sum);
            }
            cooldown.remove(cdKey);
        } else {
            markCooldown(cdKey);
        }
        String target = n == null ? "" : (n.path("patientName").asText("") + " " + n.path("itemName").asText("")).trim();
        Map<String, Object> row = actionRow(step, act.ok(), deptId, target,
                act.ok() ? ("#" + id + " " + by.realName()) : ("#" + id + " " + act.message()), "");
        row.put("ms", act.ms());
        pushRecent(row);
        actions.add(row);
        return row;
    }

    private Map<String, Object> actionRow(String step, boolean ok, long deptId, String target, String message, String extra) {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("at", LocalDateTime.now().format(TS));
        a.put("step", step);
        a.put("ok", ok);
        if (deptId > 0) {
            a.put("deptId", deptId);
        }
        if (target != null && !target.isBlank()) {
            a.put("target", target);
        }
        a.put("message", message == null ? "" : message);
        if (extra != null && !extra.isBlank()) {
            a.put("error", extra);
        }
        return a;
    }

    private void pushRecent(Map<String, Object> row) {
        synchronized (recent) {
            recent.addFirst(row);
            while (recent.size() > RECENT_LIMIT) {
                recent.removeLast();
            }
        }
    }

    private boolean inCooldown(String key) {
        LocalDateTime until = cooldown.get(key);
        if (until == null) {
            return false;
        }
        if (LocalDateTime.now().isAfter(until)) {
            cooldown.remove(key);
            return false;
        }
        return true;
    }

    private static String coolPrefix(String step) {
        if (step == null) {
            return "";
        }
        return switch (step) {
            case "DAY_SURGERY_EVALUATE" -> "eval";
            case "DAY_SURGERY_ARRANGE" -> "arrange";
            case "DAY_SURGERY_FINISH" -> "finish";
            case "DAY_SURGERY_DISCHARGE" -> "discharge";
            case "DAY_SURGERY_FOLLOW" -> "follow";
            case "DAY_SURGERY_CANCEL" -> "cancel";
            case "DAY_SURGERY_APPLY" -> "apply";
            default -> step;
        };
    }

    private void markCooldown(String key) {
        int mins = Math.max(1, cfg().getCooldownMinutes());
        cooldown.put(key, LocalDateTime.now().plusMinutes(mins));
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
            todayCreatedByDept.clear();
            usedPatients.clear();
            itemCache.clear();
        }
    }

    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        BizSimProperties.DaySurgery c = cfg();
        m.put("enabled", c.isEnabled());
        m.put("auto", c.isAuto());
        m.put("tickMinutes", c.getTickMinutes());
        m.put("deptIds", c.getDeptIds());
        m.put("maxNewPerDay", c.getMaxNewPerDay());
        m.put("round", roundNo);
        m.put("lastRoundAt", lastRoundAt == null ? null : lastRoundAt.format(TS));
        m.put("lastNote", lastNote);
        m.put("today", new LinkedHashMap<>(todayCount));
        m.put("todayCreatedByDept", new LinkedHashMap<>(todayCreatedByDept));

        Map<String, Object> roles = new LinkedHashMap<>();
        RolePool pool = journey.pool();
        if (pool != null) {
            List<String> ds = new ArrayList<>();
            List<String> ns = new ArrayList<>();
            for (Long deptId : c.getDeptIds()) {
                RoleSession d = pool.doctorByDept(deptId);
                if (d != null) {
                    ds.add(d.realName() + "@" + deptId);
                }
                RoleSession n = pool.wardNurseFor(deptId);
                if (n != null) {
                    ns.add(n.realName() + "@" + deptId);
                }
            }
            roles.put("doctors", ds);
            roles.put("nurses", ns);
        }
        m.put("roles", roles);

        List<Map<String, Object>> rows;
        synchronized (recent) {
            rows = new ArrayList<>(recent);
        }
        m.put("recent", rows);
        return m;
    }

    // ── 时间解析 ──────────────────────────────────────────────

    private static LocalDateTime timeOf(JsonNode n, String field) {
        if (n == null || !n.hasNonNull(field)) {
            return null;
        }
        String s = n.path(field).asText("").trim();
        if (s.isEmpty()) {
            return null;
        }
        try {
            String norm = s.replace('T', ' ');
            if (norm.length() > 19) {
                norm = norm.substring(0, 19);
            }
            return LocalDateTime.parse(norm, TS);
        } catch (Exception e) {
            try {
                return LocalDate.parse(s.substring(0, Math.min(10, s.length())), D).atStartOfDay();
            } catch (Exception ignore) {
                return null;
            }
        }
    }

    private static LocalDate dateOf(JsonNode n, String field) {
        if (n == null || !n.hasNonNull(field)) {
            return null;
        }
        String s = n.path(field).asText("").trim();
        if (s.isEmpty()) {
            return null;
        }
        try {
            return LocalDate.parse(s.length() > 10 ? s.substring(0, 10) : s, D);
        } catch (Exception e) {
            return null;
        }
    }
}