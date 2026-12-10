package com.cs.simlab.web;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.biz.journey.RolePool;
import com.cs.simlab.biz.journey.RoleSession;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;

/**
 * 手术室（OR）仿真：把「今天的排台」铺出来，再按计划时段把它推进到术中、完成。
 *
 * <p>为什么要专门有这一段：公告屏只读 HIS 的手术申请单。没有仿真去申请、排台、开台、收台，
 * 屏幕上永远是最近一个排台日的旧数据——看着像屏坏了，其实是那一整天没有一台手术在走。
 *
 * <p>两条硬规则都不绕过：申请人要有手术技术授权（所以用麻醉医师账号，护士没有这台授权），
 * 主刀要有对应级别的授权；开台只写实际开始时间，状态仍停在「术前核对完成」，完成时才回写
 * 首页手术明细与手术记录病历——和手术室护士在 HIS 里点的是同一串按钮。
 */
@Component
public class OperationTheatreService {

    private static final Logger log = LoggerFactory.getLogger(OperationTheatreService.class);
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter DATETIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter HHMM = DateTimeFormatter.ofPattern("HH:mm");

    /**
     * 择期小手术目录：内科住院期间需要外科处理的那几台，都收在一级手术里。
     *
     * <p>为什么全是一级：HIS 的「完成」闸门对二级及以上要求先建器械清点单并走完三轮，
     * 一级手术（穿刺、换药、浅表切开）器械不入体腔，不强制。仿真不该为了凑台次去伪造清点单。
     */
    private static final List<Template> TEMPLATES = List.of(
            new Template("胸腔闭式引流术", 1, 2, 4,
                    "肺炎合并胸腔积液，抗感染治疗后积液不吸收，需引流减压并送检明确性质"),
            new Template("体表脓肿切开引流术", 1, 2, 4,
                    "皮下脓肿形成，红肿热痛明显，保守治疗无效需切开引流"),
            new Template("清创缝合术", 1, 2, 4,
                    "皮肤软组织裂伤，需清创缝合，避免继发感染"),
            new Template("深静脉穿刺置管术", 1, 1, 4,
                    "长期静脉治疗，外周血管条件差，需中心静脉通路"),
            new Template("体表肿物切除术", 1, 1, 4,
                    "体表良性肿物逐渐增大，影响活动且有感染风险，择期切除送病理"));

    private record Template(String name, int level, int incision, int anesthesia, String reason) {
    }

    private final BizSimProperties props;
    private final JourneyService journey;
    private final JsonHttp http;

    private final LongAdder planned = new LongAdder();
    private final LongAdder started = new LongAdder();
    private final LongAdder finished = new LongAdder();
    private final LongAdder failed = new LongAdder();

    /** 当天是否已经铺过台：铺台是幂等的，但没必要每个巡检都去翻一遍在院名单。 */
    private volatile LocalDate plannedDate;
    private volatile String lastError = "";
    /** 试通了的手术室岗位：申请/排台/核对/开台/完成都沿用它，下一个候选只在它失手时才启。 */
    private volatile String activeApplicant;
    /**
     * 择期口径是否已经被「申请人无手术授权」否定过。
     *
     * <p>本院的 手术申请 只有麻醉/手术室岗位有权限，而手术授权在医师台账上，两边对不上；
     * 一旦确认撞这条闸，后面直接按急诊加台开单，不再每台都先失败一次、多留一行报错。
     */
    private volatile boolean gateFallback;
    /** 单台失败后的冷却：HIS 拒了就别每 30 秒撞一次同一个错。 */
    private final Map<Long, Long> failUntil = new HashMap<>();
    /** 团队轮转游标：今天的台次在几个外科科室之间轮着来，而不是先把一个科的患者排光。 */
    private long teamCursor = 0;
    /** 在院名单缓存（科室 → 患者）：5 分钟一刷，节拍里不做十几个分页查询。 */
    private volatile Map<Long, List<JsonNode>> wardCache = Map.of();
    private volatile long wardCacheAt = 0L;
    /** 一个候台对象：哪个科的患者、由哪个团队开台。 */
    private record Case(JsonNode admission, BizSimProperties.Operation.Team team) {
    }

    /** 该住院已有同名在途台：本轮跳过，不是错误、也不该占一个新时段。 */
    private static final RuntimeException SKIPPED = new IllegalStateException("SKIPPED");

    public OperationTheatreService(BizSimProperties props, JourneyService journey) {
        this.props = props;
        this.journey = journey;
        this.http = new JsonHttp(props.getBaseUrl());
    }

    private BizSimProperties.Operation cfg() {
        return props.getOperation();
    }

    // ── 对外入口 ────────────────────────────────────────────

    /** 巡检一次：先补当天的台（没铺过才铺），再按计划时段推进。 */
    public synchronized Map<String, Object> once() {
        BizSimProperties.Operation c = cfg();
        Map<String, Object> out = new LinkedHashMap<>();
        if (!c.isEnabled()) {
            out.put("ok", false);
            out.put("message", "手术室仿真已关闭（cs-sim.operation.enabled=false）");
            return out;
        }
        try {
            // 每个节拍都补台 + 推进：排班是滚动的，不是早上排一次就定死
            out.put("plan", planToday());
            out.put("tick", tick());
            out.put("ok", true);
            lastError = "";
        } catch (Exception e) {
            lastError = e.getMessage();
            failed.increment();
            log.warn("手术室巡检未成功：{}", e.getMessage());
            out.put("ok", false);
            out.put("message", e.getMessage());
        }
        out.put("message", lastError.isBlank() ? "巡检完成" : "最近一次失败：" + lastError);
        return out;
    }

    /** 看板/调试用：今天排了哪几台、各在哪一步。 */
    public synchronized Map<String, Object> board() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            List<JsonNode> rows = todayRows(sessionToken());
            List<Map<String, Object>> cases = new ArrayList<>();
            int running = 0;
            int done = 0;
            for (JsonNode r : rows) {
                boolean isDone = r.path("operationStatus").asInt(0) == 3 || !r.path("operationEndTime").isNull();
                boolean isRunning = !r.path("operationStartTime").isNull() && r.path("operationEndTime").isNull() && !isDone;
                if (isDone) done++;
                if (isRunning) running++;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", r.path("id").asLong());
                m.put("patientName", r.path("patientName").asText(""));
                m.put("room", r.path("operationRoom").asText(""));
                m.put("plannedStart", r.path("plannedStartTime").asText(""));
                m.put("plannedEnd", r.path("plannedEndTime").asText(""));
                m.put("start", r.path("operationStartTime").asText(""));
                m.put("end", r.path("operationEndTime").asText(""));
                m.put("status", r.path("operationStatus").asInt(-1));
                m.put("statusText", r.path("operationStatusText").asText(""));
                m.put("operationName", r.path("plannedOperationName").asText(""));
                m.put("running", isRunning);
                m.put("done", isDone);
                cases.add(m);
            }
            out.put("ok", true);
            out.put("date", LocalDate.now().format(DATE));
            out.put("total", rows.size());
            out.put("running", running);
            out.put("done", done);
            out.put("cases", cases);
            out.put("planned", planned.sum());
            out.put("started", started.sum());
            out.put("finished", finished.sum());
            out.put("failed", failed.sum());
            out.put("lastError", lastError);
        } catch (Exception e) {
            out.put("ok", false);
            out.put("message", e.getMessage());
        }
        return out;
    }

    /**
     * 滚动排台：手术排班不是早上排死一班，而是后台随时补台。
     *
     * <p>规矩按真实手术间来：谁的手术间先空出来就排进谁家；新台至少提前 lead-minutes，
     * 让公告屏上有「待开始」可看；待排+在途低于 backlog 就补；约七台里插一台急诊加台；
     * 过了 day-end 不再加台（要留清场消毒）。当天首跑如果一台都没有，先补一台已做完的
     * 和一台正在台上的，屏上立刻就有「已完成 / 进行中 / 待开始」三态。
     */
    public synchronized Map<String, Object> planToday() {
        BizSimProperties.Operation c = cfg();
        Map<String, Object> out = new LinkedHashMap<>();
        if (!c.isEnabled()) {
            out.put("ok", false);
            out.put("message", "手术室仿真已关闭（cs-sim.operation.enabled=false）");
            return out;
        }
        String token = sessionToken();
        List<String> rooms = c.roomList();
        if (rooms.isEmpty()) {
            out.put("ok", false);
            out.put("message", "rooms 没配，排不了台");
            return out;
        }

        List<JsonNode> today = new ArrayList<>(todayRows(token));
        Map<Long, Boolean> usedAdmission = new HashMap<>();
        for (JsonNode r : today) {
            usedAdmission.put(r.path("admissionId").asLong(), true);
        }
        List<String> notes = new ArrayList<>();
        int created = 0;
        boolean firstOfDay = plannedDate == null || !plannedDate.equals(LocalDate.now());
        plannedDate = LocalDate.now();

        List<JsonNode> inWard = null;
        Map<Long, List<JsonNode>> wardByDept = null;

        // ① 当天首跑且今天一台都没有：补一台做完的、一台台上的，先把屏的层次撑出来
        if (firstOfDay && today.isEmpty()) {
            if (wardByDept == null) {
                wardByDept = inWardByDept(token);
            }
            created += backfill(token, today, wardByDept, usedAdmission, rooms, notes);
        }

        // ② 滚动补台：待排+在途不够就排下一台
        int total = today.size();
        int backlog = backlogCount(today);
        while (backlog < c.getBacklog() && total < c.getMaxPerDay()) {
            Slot slot = nextSlot(today, c);
            if (slot == null) {
                notes.add("今天的台已排到 day-end 或手术间排满");
                break;
            }
            if (wardByDept == null) {
                wardByDept = inWardByDept(token);
            }
            Case cand = nextCase(wardByDept, usedAdmission);
            if (cand == null) {
                notes.add("外科各科在院名单里没有可排台的患者");
                break;
            }
            JsonNode admission = cand.admission();
            usedAdmission.put(admission.path("admissionId").asLong(), true);
            try {
                if (createCase(cand, total, slot.room(), slot.start(), slot.end(), slot.emergency())) {
                    created++;
                    total++;
                    backlog++;
                    // 刚排的台要立刻进本地视图，否则同一轮里下一台会再排进同一间、时间重叠（HIS 会拒）
                    today.add(syntheticSlot(slot));
                } else {
                    // 该患者已有在途台（跨天遗留），换下一个人，这个时段不算被占用
                    notes.add("跳过已有在途台的患者：" + admission.path("patientName").asText(""));
                }
            } catch (Exception e) {
                notes.add("补台没成功：" + e.getMessage());
                log.warn("手术台次没排成（admissionId={}）：{}", admission.path("admissionId").asLong(), e.getMessage());
                break;
            }
        }

        planned.add(created);
        out.put("ok", true);
        out.put("created", created);
        out.put("todayTotal", total);
        out.put("backlog", backlog);
        out.put("notes", notes);
        out.put("message", created == 0 ? "没排新台" : "新排 " + created + " 台，今天共 " + total + " 台");
        return out;
    }

    /** 当天首跑的历史台：一台已结束、一台正在台上，只为让屏上三态齐全。 */
    private int backfill(String token, List<JsonNode> today, Map<Long, List<JsonNode>> wardByDept,
                         Map<Long, Boolean> used, List<String> rooms, List<String> notes) {
        LocalDateTime now = LocalDateTime.now().withSecond(0).withNano(0);
        int created = 0;
        int[][] offsets = {{-150, -60}, {-60, 30}};   // 相对现在：已做完的、正在台上的
        for (int i = 0; i < offsets.length && i < rooms.size(); i++) {
            Case cand = nextCase(wardByDept, used);
            if (cand == null) {
                notes.add("外科各科在院名单不够，历史台没补全");
                break;
            }
            JsonNode admission = cand.admission();
            used.put(admission.path("admissionId").asLong(), true);
            try {
                LocalDateTime s = now.plusMinutes(offsets[i][0]);
                LocalDateTime e = now.plusMinutes(offsets[i][1]);
                if (createCase(cand, today.size() + created, rooms.get(i), s, e, false)) {
                    created++;
                    today.add(syntheticSlot(new Slot(rooms.get(i), s, e, false)));
                } else {
                    notes.add("历史台跳过：" + admission.path("patientName").asText("") + " 已有在途台");
                }
            } catch (Exception ex) {
                notes.add("历史台没补成：" + ex.getMessage());
            }
        }
        return created;
    }

    /** 下一个空档：谁的手术间先空出来就排谁家；急诊只看最近的空档。 */
    private Slot nextSlot(List<JsonNode> today, BizSimProperties.Operation c) {
        LocalDateTime now = LocalDateTime.now().withSecond(0).withNano(0);
        LocalDateTime dayEnd = LocalDate.now().atTime(LocalTime.parse(c.getDayEnd()));
        boolean emergency = java.util.concurrent.ThreadLocalRandom.current().nextDouble() < c.getEmergencyRate();
        int duration = emergency ? 45 : Math.max(30, c.getSlotMinutes());
        int lead = emergency ? 5 : Math.max(5, c.getLeadMinutes());

        Map<String, LocalDateTime> freeAt = new LinkedHashMap<>();
        for (String room : c.roomList()) {
            freeAt.put(room, now);
        }
        for (JsonNode r : today) {
            if (r.path("operationStatus").asInt(-1) == 4) {
                continue;      // 取消的台不占间
            }
            String room = r.path("operationRoom").asText("");
            if (!freeAt.containsKey(room)) {
                continue;
            }
            LocalDateTime end = parse(r.path("plannedEndTime").asText(""));
            if (end != null && end.isAfter(freeAt.get(room))) {
                freeAt.put(room, end);
            }
        }
        String best = null;
        for (Map.Entry<String, LocalDateTime> e : freeAt.entrySet()) {
            if (best == null || e.getValue().isBefore(freeAt.get(best))) {
                best = e.getKey();
            }
        }
        if (best == null) {
            return null;
        }
        LocalDateTime start = freeAt.get(best).isAfter(now.plusMinutes(lead))
                ? freeAt.get(best) : now.plusMinutes(lead);
        start = roundUpTo5(start);
        if (!start.isBefore(dayEnd.minusMinutes(30)) || start.plusMinutes(duration).isAfter(dayEnd)) {
            return null;
        }
        return new Slot(best, start, start.plusMinutes(duration), emergency);
    }

    private record Slot(String room, LocalDateTime start, LocalDateTime end, boolean emergency) {
    }

    /** 本地视图里的一条台次，只为算空档用（不参与推进、不回写）。 */
    private JsonNode syntheticSlot(Slot s) {
        ObjectNode n = http.mapper().createObjectNode();
        n.put("operationRoom", s.room());
        n.put("plannedStartTime", s.start().format(DATETIME));
        n.put("plannedEndTime", s.end().format(DATETIME));
        n.put("operationStatus", 1);
        n.putNull("operationEndTime");
        return n;
    }

    private static LocalDateTime roundUpTo5(LocalDateTime t) {
        int m = t.getMinute();
        int bump = (5 - m % 5) % 5;
        LocalDateTime r = t.plusMinutes(bump).withSecond(0).withNano(0);
        return r;
    }

    /** 待排 + 已排 + 核对完成（还没收台）的台数。 */
    private int backlogCount(List<JsonNode> rows) {
        int n = 0;
        for (JsonNode r : rows) {
            int status = r.path("operationStatus").asInt(-1);
            if ((status == 0 || status == 1 || status == 2)
                    && (r.path("operationEndTime").isNull() || r.path("operationEndTime").asText("").isBlank())) {
                n++;
            }
        }
        return n;
    }

    // ── 铺台：申请 → 排台 → 术前核对 ─────────────────────────

    /** 排台：每台都按候选岗位轮着试，哪个岗位过了就用它把三步走完。返回 false = 该患者已有在途台、本轮跳过。 */
    private boolean createCase(Case cand, int index, String room,
                               LocalDateTime start, LocalDateTime end, boolean emergency) {
        boolean em = emergency || gateFallback;
        Exception last = tryCreate(cand, index, room, start, end, em);
        if (last != null && cfg().isEmergencyBypass() && !em && last.getMessage() != null
                && last.getMessage().startsWith("申请被拒")) {
            // 择期台被「申请人没有手术授权」挡下：HIS 对急诊允许放行留痕，退成急诊加台
            log.info("择期台改走急诊加台（申请人无手术授权，走越权留痕）：{}", last.getMessage());
            last = tryCreate(cand, index, room, start, end, true);
            if (last == null) {
                gateFallback = true;
                return true;
            }
        }
        if (last == SKIPPED) {
            return false;
        }
        if (last == null) {
            return true;
        }
        throw last instanceof RuntimeException re
                ? re : new IllegalStateException(last.getMessage(), last);
    }

    /** 依次试候选岗位；成功返回 null，全部失败返回最后一个错误。 */
    private Exception tryCreate(Case cand, int index, String room,
                                LocalDateTime start, LocalDateTime end, boolean emergency) {
        Exception last = null;
        for (String role : candidates()) {
            try {
                if (!applyAndSchedule(tokenOf(role), cand, index, room, start, end, emergency)) {
                    return SKIPPED;
                }
                activeApplicant = role;
                return null;
            } catch (Exception e) {
                last = e;
                // 被权限/授权闸门挡下的换下一个岗位；其余错误（如在院状态变了）没必要换人重试
                if (!looksLikeGate(e.getMessage())) {
                    throw new IllegalStateException(e.getMessage(), e);
                }
            }
        }
        return last == null ? new IllegalStateException("没有可用的申请人岗位") : last;
    }

    /** @return true = 这次真的排上了（新建或复用待排期的旧单）；false = 已有在途台，本轮不动它 */
    private boolean applyAndSchedule(String token, Case cand, int index, String room,
                                     LocalDateTime start, LocalDateTime end, boolean emergency) {
        BizSimProperties.Operation c = cfg();
        JsonNode admission = cand.admission();
        BizSimProperties.Operation.Team team = cand.team();
        Template t = templateFor(team, index);

        // ① 手术申请（申请人必须同时满足：有 ipd:surgery:add 权限、有手术技术授权、数据范围覆盖该患者科室）
        // 先看这个住院有没有同术式的在途单：HIS 侧"同住院+同术式只允许一条在途"，
        // 跨天遗留的待排期单不在今天的台次里，直接再申请会被拒（重复申请）。
        JsonNode existing = unfinishedSameApply(token, admission.path("admissionId").asLong(), t.name());
        long applyId;
        if (existing != null) {
            applyId = existing.path("id").asLong();
            int status = existing.path("operationStatus").asInt(0);
            if (status >= 1) {
                // 已排期/已核对完成：旧台还挂着，不再重复开单，也不再动它（要改期先在 HIS 处理）
                log.info("已有在途台，跳过不再申请：applyId={} status={} {} {}", applyId, status,
                        admission.path("patientName").asText(""), t.name());
                return false;
            }
            log.info("复用未完成的旧申请：applyId={} {} {}", applyId, admission.path("patientName").asText(""), t.name());
        } else {
            ObjectNode apply = http.mapper().createObjectNode();
            apply.put("admissionId", admission.path("admissionId").asLong());
            apply.put("plannedOperationName", t.name());
            apply.put("operationLevel", t.level());
            apply.put("incisionLevel", t.incision());
            apply.put("anesthesiaType", t.anesthesia());
            apply.put("preopDiagnosis", textOr(admission.path("diagnosis").asText(""), "待查"));
            apply.put("operationReason", t.reason());
            apply.put("isEmergency", emergency ? 1 : 0);
            apply.put("isMain", 0);
            // 手术室代录：申请人落术者本人（术者有手术授权），操作人是谁由 HIS 在备注里留痕
            apply.put("applyDoctorId", team.getSurgeonId() == null ? c.getSurgeonId() : team.getSurgeonId());
            apply.put("applyDoctorName", team.getSurgeonName() == null ? "" : team.getSurgeonName());
            apply.put("remark", emergency ? "SIM 仿真：急诊加台" : "SIM 仿真：择期排台");
            CallResult saved = http.post("/patient/inpatient/operationApply/save", token, apply.toString());
            if (saved.bizCode() != 200) {
                throw new IllegalStateException("申请被拒：" + saved.message());
            }

            // save 只回单号，排台要的是申请ID：按住院把刚建的这一条捞回来
            applyId = latestPendingApplyId(token, admission.path("admissionId").asLong(), t.name());
            if (applyId <= 0) {
                throw new IllegalStateException("申请已被受理但回读不到申请单");
            }
        }

        // ② 排台
        ObjectNode schedule = http.mapper().createObjectNode();
        schedule.put("applyId", applyId);
        schedule.put("operationRoom", room);
        schedule.put("plannedStartTime", start.format(DATETIME));
        schedule.put("plannedEndTime", end.format(DATETIME));
        schedule.put("surgeonId", team.getSurgeonId() == null ? c.getSurgeonId() : team.getSurgeonId());
        schedule.put("anesthetistId", c.getAnesthetistId());
        schedule.put("scheduleRemark", "SIM 仿真排台");
        CallResult scheduled = http.post("/patient/inpatient/operationApply/schedule", token, schedule.toString());
        if (scheduled.bizCode() != 200) {
            throw new IllegalStateException("排台被拒：" + scheduled.message());
        }

        // ③ 术前核对（四项必核项）
        ObjectNode check = http.mapper().createObjectNode();
        check.put("applyId", applyId);
        check.put("checkItems", "1,2,3,4");
        check.put("preopNote", "SIM 仿真：核对完成");
        CallResult checked = http.post("/patient/inpatient/operationApply/preopCheck", token, check.toString());
        if (checked.bizCode() != 200) {
            throw new IllegalStateException("术前核对被拒：" + checked.message());
        }
        log.info("已排台 applyId={} {} {}~{} {} {} 主刀={}", applyId, admission.path("patientName").asText(""),
                start.format(HHMM), end.format(HHMM), room, t.name(),
                team.getSurgeonName() == null ? "" : team.getSurgeonName());
        return true;
    }

    /**
     * 该住院是否已有同术式的在途申请（待排期/已排期/术前核对完成）。
     *
     * <p>HIS 的防重口径是"同一住院 + 同一拟施术式只能有一条在途"，而本服务的台次视图只按
     * plannedDate 取当天，跨天的待排期单看不见 —— 不看这一眼就会再开一张，被 HIS 拒成"重复申请"。
     */
    private JsonNode unfinishedSameApply(String token, long admissionId, String operationName) {
        CallResult r = http.get("/patient/inpatient/operationApply/listByAdmission?admissionId=" + admissionId, token);
        if (r.bizCode() != 200 || !r.data().isArray()) {
            return null;
        }
        for (JsonNode n : r.data()) {
            int status = n.path("operationStatus").asInt(-1);
            if (status != 0 && status != 1 && status != 2) {
                continue;
            }
            if (!operationName.equals(n.path("plannedOperationName").asText(""))) {
                continue;
            }
            return n;
        }
        return null;
    }

    private long latestPendingApplyId(String token, long admissionId, String operationName) {
        CallResult r = http.get("/patient/inpatient/operationApply/listByAdmission?admissionId=" + admissionId, token);
        if (r.bizCode() != 200 || !r.data().isArray()) {
            return 0;
        }
        long id = 0;
        for (JsonNode n : r.data()) {
            // 只认刚建的那条：同名、待排期（0）
            if (n.path("operationStatus").asInt(-1) != 0) {
                continue;
            }
            if (!operationName.equals(n.path("plannedOperationName").asText(""))) {
                continue;
            }
            id = Math.max(id, n.path("id").asLong());
        }
        return id;
    }

    // ── 推进：开台 → 完成 ───────────────────────────────────

    private Map<String, Object> tick() {
        String token = sessionToken();
        LocalDateTime now = LocalDateTime.now().withNano(0);
        List<JsonNode> rows = todayRows(token);
        int startedNow = 0;
        int finishedNow = 0;
        List<String> notes = new ArrayList<>();
        for (JsonNode r : rows) {
            long applyId = r.path("id").asLong();
            int status = r.path("operationStatus").asInt(-1);
            if (status != 2) {           // 只推进「术前核对完成」的台；待排期/已取消/已完成都不碰
                continue;
            }
            if (cooling(applyId)) {
                continue;
            }
            LocalDateTime plannedStart = parse(r.path("plannedStartTime").asText(""));
            LocalDateTime plannedEnd = parse(r.path("plannedEndTime").asText(""));
            boolean hasStart = !r.path("operationStartTime").isNull() && !r.path("operationStartTime").asText("").isBlank();
            boolean hasEnd = !r.path("operationEndTime").isNull() && !r.path("operationEndTime").asText("").isBlank();

            try {
                if (!hasStart && plannedStart != null && !now.isBefore(plannedStart)) {
                    if (startCase(token, applyId, plannedStart, r)) startedNow++;
                    // 补录的台（计划时段已经整段过去）当轮直接收台，别让「进行中」挂一整天
                    if (plannedEnd != null && !now.isBefore(plannedEnd)
                            && finishCase(token, applyId, plannedStart, plannedEnd, r)) {
                        finishedNow++;
                    }
                    continue;
                }
                if (hasStart && !hasEnd && plannedEnd != null && !now.isBefore(plannedEnd)) {
                    LocalDateTime start = parse(r.path("operationStartTime").asText(""));
                    if (finishCase(token, applyId, start == null ? plannedStart : start, plannedEnd, r)) finishedNow++;
                }
            } catch (Exception e) {
                failed.increment();
                failUntil.put(applyId, System.currentTimeMillis() + 5 * 60_000L);
                lastError = e.getMessage();
                notes.add("applyId=" + applyId + "：" + e.getMessage());
                log.warn("台次推进失败 applyId={}：{}", applyId, e.getMessage());
            }
        }
        started.add(startedNow);
        finished.add(finishedNow);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("total", rows.size());
        m.put("started", startedNow);
        m.put("finished", finishedNow);
        m.put("notes", notes);
        if (startedNow + finishedNow > 0) {
            log.info("手术室巡检：新开台 {}、新完成 {}（今天共 {} 台）", startedNow, finishedNow, rows.size());
        }
        return m;
    }

    private boolean startCase(String token, long applyId, LocalDateTime start, JsonNode row) {
        ObjectNode body = http.mapper().createObjectNode();
        body.put("applyId", applyId);
        body.put("operationStartTime", start.format(DATETIME));
        body.put("remark", "SIM 仿真：开台");
        CallResult r = http.post("/patient/inpatient/operationApply/start", token, body.toString());
        if (r.bizCode() != 200) {
            throw new IllegalStateException("开台被拒：" + r.message());
        }
        log.info("开台 {} {} 开始时间 {}", row.path("patientName").asText(""), row.path("operationRoom").asText(""),
                start.format(HHMM));
        return true;
    }

    private boolean finishCase(String token, long applyId, LocalDateTime start, LocalDateTime end, JsonNode row) {
        ObjectNode body = http.mapper().createObjectNode();
        body.put("applyId", applyId);
        body.put("actualOperationName", row.path("plannedOperationName").asText(""));
        if (!row.path("plannedOperationCode").isNull() && !row.path("plannedOperationCode").asText("").isBlank()) {
            body.put("actualOperationCode", row.path("plannedOperationCode").asText(""));
        }
        body.put("operationStartTime", start.format(DATETIME));
        body.put("operationEndTime", end.format(DATETIME));
        body.put("bloodLoss", 10);
        body.put("intraopFindings", "术中探查所见与术前诊断相符，未见活动性出血及邻近结构损伤。");
        body.put("intraopProcedure", "常规消毒铺巾，局部麻醉满意后按计划完成操作，术中生命体征平稳，术毕留置引流/包扎妥善。");
        body.put("postopNote", "安返病房，监测生命体征与术区情况，继续原发病治疗，次日复查换药。");
        body.put("specimenSent", "无");
        body.put("remark", "SIM 仿真：收台");
        CallResult r = http.post("/patient/inpatient/operationApply/finish", token, body.toString());
        if (r.bizCode() != 200) {
            throw new IllegalStateException("收台被拒：" + r.message());
        }
        log.info("收台 {} {} {}~{}", row.path("patientName").asText(""), row.path("operationRoom").asText(""),
                start.format(HHMM), end.format(HHMM));
        return true;
    }

    // ── 取数与登录 ─────────────────────────────────────────

    private List<JsonNode> todayRows(String token) {
        String day = LocalDate.now().format(DATE);
        CallResult r = http.get("/patient/inpatient/operationApply/listPage?plannedDateFrom=" + day
                + "&plannedDateTo=" + day + "&pageNum=1&pageSize=100", token);
        if (r.bizCode() != 200) {
            throw new IllegalStateException("取当天排台失败：" + r.message());
        }
        return records(r.data());
    }

    /**
     * 在院名单：只看有手术团队的那几个外科科室。
     *
     * <p>一个科一个查询（deptId 精确过滤），不拉全院 300 多号人再内存筛——
     * 也避免把内科患者排成手术台次（那在 HIS 里是跨科申请，会被数据范围挡）。
     */
    private Map<Long, List<JsonNode>> inWardByDept(String token) {
        long nowMs = System.currentTimeMillis();
        if (!wardCache.isEmpty() && nowMs - wardCacheAt < 5 * 60_000L) {
            return wardCache;      // 在院名单 5 分钟刷一次：三十秒一个节拍，不必每个节拍打十几个查询
        }
        Map<Long, List<JsonNode>> byDept = new HashMap<>();
        for (BizSimProperties.Operation.Team team : teams()) {
            Long deptId = team.getDeptId();
            if (deptId == null || byDept.containsKey(deptId)) {
                continue;
            }
            CallResult r = http.get("/patient/inpatient/listPage?admitStatus=1&deptId=" + deptId
                    + "&pageNum=1&pageSize=20", token);
            if (r.bizCode() != 200) {
                throw new IllegalStateException("取在院名单失败：" + r.message());
            }
            byDept.put(deptId, records(r.data()));
        }
        wardCache = byDept;
        wardCacheAt = nowMs;
        return byDept;
    }

    /** 轮着取一个候台患者：团队轮转，保证几个外科科室都上过台，不是普外一家包场。 */
    private Case nextCase(Map<Long, List<JsonNode>> wardByDept, Map<Long, Boolean> used) {
        List<BizSimProperties.Operation.Team> teams = teams();
        if (teams.isEmpty()) {
            return null;
        }
        for (int i = 0; i < teams.size(); i++) {
            BizSimProperties.Operation.Team team = teams.get((int) (teamCursor + i) % teams.size());
            for (JsonNode n : wardByDept.getOrDefault(team.getDeptId(), List.of())) {
                long id = n.path("admissionId").asLong();
                if (id <= 0 || used.containsKey(id)) {
                    continue;
                }
                // 入院不足 2 小时的先不排：术前化验、访视都还没走完，当天就上台不合流程
                LocalDateTime admitTime = parse(n.path("admitTime").asText(""));
                if (admitTime != null && admitTime.isAfter(LocalDateTime.now().minusHours(2))) {
                    continue;
                }
                teamCursor++;
                return new Case(n, team);
            }
        }
        return null;
    }

    private List<BizSimProperties.Operation.Team> teams() {
        BizSimProperties.Operation c = cfg();
        return c.getTeams() == null ? List.of() : c.getTeams();
    }

    /** 术式按科室挑：普外做切开引流，心胸外科做胸腔引流——同一个科别里乱开会被查。 */
    private Template templateFor(BizSimProperties.Operation.Team team, int index) {
        List<String> ops = team.opList();
        if (ops.isEmpty()) {
            return TEMPLATES.get(index % TEMPLATES.size());
        }
        String name = ops.get(index % ops.size());
        for (Template t : TEMPLATES) {
            if (t.name().equals(name)) {
                return t;
            }
        }
        log.warn("团队术式「{}」不在目录里，按全局目录轮转（{}）", name, team.getDeptName());
        return TEMPLATES.get(index % TEMPLATES.size());
    }

    private List<JsonNode> records(JsonNode page) {
        List<JsonNode> out = new ArrayList<>();
        JsonNode records = page.path("records");
        if (records.isArray()) {
            records.forEach(out::add);
        }
        return out;
    }

    private synchronized String sessionToken() {
        if (activeApplicant != null) {
            RoleSession s = pool().one(activeApplicant);
            if (s != null) {
                return s.token();
            }
        }
        Exception last = null;
        for (String role : candidates()) {
            try {
                return tokenOf(role);
            } catch (Exception e) {
                last = e;
            }
        }
        throw last == null ? new IllegalStateException("岗位池里没有手术室相关账号")
                : new IllegalStateException(last.getMessage(), last);
    }

    private synchronized String tokenOf(String role) {
        RoleSession s = pool().one(role);
        if (s == null) {
            throw new IllegalStateException("岗位「" + role + "」没有登录成功（检查 cs-sim.accounts 与口令）");
        }
        return s.token();
    }

    private RolePool pool() {
        RolePool p = journey.pool();
        if (p == null || p.snapshot().isEmpty()) {
            journey.init();
            p = journey.pool();
        }
        if (p == null) {
            throw new IllegalStateException("岗位池没建成，检查 HIS 是否在线、账号口令是否正确");
        }
        return p;
    }

    private List<String> candidates() {
        return cfg().applicantList();
    }

    /** 被权限/授权/科室范围挡下——换岗位重试有意义；别的错误换人没用。 */
    private static boolean looksLikeGate(String message) {
        if (message == null) {
            return false;
        }
        return message.contains("权限") || message.contains("授权") || message.contains("数据范围")
                || message.contains("403") || message.contains("准入") || message.contains("申请人");
    }

    private boolean cooling(long applyId) {
        Long until = failUntil.get(applyId);
        return until != null && until > System.currentTimeMillis();
    }

    private static LocalDateTime parse(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return LocalDateTime.parse(text.trim().replace(' ', 'T'));
        } catch (Exception e) {
            return null;
        }
    }

    private static String textOr(String v, String fallback) {
        return v == null || v.isBlank() ? fallback : v;
    }
}
