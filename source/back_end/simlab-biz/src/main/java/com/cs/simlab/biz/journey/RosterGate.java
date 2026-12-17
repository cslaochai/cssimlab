package com.cs.simlab.biz.journey;

import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 排班闸门：写班之前先看这个人这段时段是不是已经被占走了；写失败之后判断该换账号还是换人。
 *
 * <p>为什么需要它：门诊出诊、科室在岗、总值班三条链路写的是<b>同一张</b>出勤事实表
 * {@code biz_schedule}，谁先写谁占位。后写的只要和已有班次撞上，HIS 按「岗后最短休息」
 * 和「时段重叠」整条拒掉。过去每条链路只读自己那张表（门诊只读 {@code /schedule/list}），
 * 于是「总值班夜班 + 次日门诊」「总值班白班 + 同时段门诊」这类<b>必然</b>冲突每轮都要撞一遍，
 * 而且撞完还会换班次、换诊室、换写账号重试，一次逻辑失败被放大成几十条 500。
 *
 * <p>判断口径照 HIS 的实现来（{@code StaffScheduleServiceImpl#assertNoOverlap} /
 * {@code StaffPlanRuleServiceImpl#assertRestAfterNight}），不自己发明规则：
 * 班次摊成「日期 + 起止时刻」，跨零点的结束点算次日；夜班结束后还要压上它自己的
 * {@code need_rest_hours} 才允许排下一个班。
 */
public final class RosterGate {

    private static final Logger log = LoggerFactory.getLogger(RosterGate.class);

    /** 出勤状态：1-上班。只有上班行会撞时段，休息/请假行不构成时间冲突。 */
    private static final int DUTY_WORK = 1;
    /** 岗位类别：1-医生。 */
    private static final int STAFF_DOCTOR = 1;
    /** 排班单元：1-科室。 */
    private static final int ORG_DEPT = 1;
    /** 排班单元：3-全院。总值班挂的是全院单元，dept_id 是 0，按科室查不到，必须单独拉一份。 */
    private static final int ORG_HOSPITAL = 3;
    private static final int PAGE_SIZE = 200;
    private static final int MAX_PAGES = 3;
    /** 占用快照的天数半径：±3 天足够数清「连续夜班」（上限一般 2~3 天）。 */
    private static final int WINDOW_DAYS = 3;
    /** 占用快照的新鲜度：同一轮里多个科室/多个日期共用一份读，超过这个时长才重拉。 */
    private static final long TTL_MS = 10 * 60 * 1000L;
    private static final int CACHE_LIMIT = 400;

    private final JsonHttp http;

    /** 班次目录：夜班标记与岗后休息时长照班次自己的配置算，不去猜「几点算夜班」。 */
    private volatile Map<Long, Shift> shifts;

    /** 单元 → 连续夜班上限：(orgType|orgId|staffType|shiftId) → 天数上限。 */
    private volatile Map<String, Integer> nightLimits;
    private final AtomicBoolean rulesQuiet = new AtomicBoolean();
    /** (科室|日期) → 该科室医生 ±1 天已占的时段。 */
    private final Map<String, Day> cache = new LinkedHashMap<>();
    /** 已提示过「读不到」的科室：同一处不重复刷屏。 */
    private final Set<String> warnedDepts = new HashSet<>();

    public RosterGate(JsonHttp http) {
        this.http = http;
    }

    // ───────────────────────── 错误处置策略 ─────────────────────────

    /** HIS 业务异常的类型。类型决定后续动作，字符串本身不决定。 */
    public enum Kind {
        /** 没权限/不在数据范围内：换账号可能就过了。 */
        PERMISSION,
        /** 排班规则冲突：换账号没用，换人/换天。 */
        RULE,
        /** 已经排过：按已排处理，不算失败。 */
        DUPLICATE,
        /** 系统内部错误/超时：退避重试。 */
        SYSTEM,
        /** 没认出来：只记一次，不乱重试。 */
        UNKNOWN
    }

    /**
     * 一次失败该怎么处理。
     *
     * @param kind         错误类型
     * @param switchAccount 换个写账号有没有意义（只有权限类才有）
     * @param giveUpPerson  这个人这一天还要不要继续试（规则冲突就没有第二种写法能过）
     * @param advice        写进日志的人话
     */
    public record Verdict(Kind kind, boolean switchAccount, boolean giveUpPerson, String advice) {
    }

    public static Verdict judge(int bizCode, String message) {
        String m = message == null ? "" : message;
        if (bizCode == 403 || m.contains("无权") || m.contains("无权限") || m.contains("没有权限")
                || m.contains("数据范围") || m.contains("越权")) {
            return new Verdict(Kind.PERMISSION, true, false, "换有全院数据范围的岗位重写");
        }
        if (m.contains("时间重叠") || m.contains("接不上") || m.contains("要休到")
                || m.contains("已排休息") || m.contains("已经排了班") || m.contains("连续排夜班")
                || m.contains("不能同时排成") || m.contains("人不在院") || m.contains("不属于")) {
            return new Verdict(Kind.RULE, false, true, "这个时段已经被人占走，换人/换天");
        }
        if (m.contains("已经排过") || m.contains("已存在") || m.contains("重复排班")
                // 提交/审核是幂等的：这周已经提交过、这条已经发布过，HIS 用状态位拒第二次
                || m.contains("只有草稿状态的排班可以提交审核") || m.contains("只有待审核状态的排班可以审核发布")
                || m.contains("已提交")
                || m.contains("已发布") || m.contains("已审核") || m.contains("没有草稿")) {
            return new Verdict(Kind.DUPLICATE, false, false, "当作已办过，不重复提交");
        }
        if (bizCode <= 0) {
            // code=500 是 HIS 的统一业务异常码（HTTP 仍 200），不能当系统错误：那会让所有
            // 认不出的校验都走「退避重试」。真正的系统层问题表现为拿不到业务码（0/-1）
            return new Verdict(Kind.SYSTEM, false, false, "被测系统没回业务码，退避后重试");
        }
        return new Verdict(Kind.UNKNOWN, false, false, "没认出来的错误，只记一次");
    }

    /**
     * 兜底判定器：规则表认不出来的文案交给它（可选，{@link RosterArbiter} 是模型实现）。
     *
     * <p>接口只有这一个方法，返回的也是同一个 {@link Verdict}：换实现不动调用方，
     * 换成模型、换成查表、换成人工规则库都是同一处。
     */
    public interface Arbiter {
        /** 判不出来返回 null，调用方退回「记一次不重试」。 */
        Verdict arbitrate(int bizCode, String message, String context);
    }

    private volatile Arbiter arbiter;

    public void setArbiter(Arbiter arbiter) {
        this.arbiter = arbiter;
    }

    /**
     * 先查规则表，认不出来才问兜底判定器。
     *
     * <p>规则表之所以在前：它零成本、可预期、不受网络影响；模型只处理「没见过的新说法」。
     * 这样模型挂了、慢了、乱答，都只是退回老行为，不会把排班链路拖下水。
     */
    public Verdict verdict(int bizCode, String message, String context) {
        Verdict base = judge(bizCode, message);
        Arbiter a = arbiter;
        if (base.kind() != Kind.UNKNOWN) {
            return base;
        }
        if (a == null) {
            noteUnknown(message);
            return base;
        }
        Verdict decided = a.arbitrate(bizCode, message, context);
        if (decided == null) {
            noteUnknown(message);
            return base;
        }
        return decided;
    }

    /** 规则表兜不住的文案：去重记一次，方便后面把新说法补成规则，而不是埋在日志里。 */
    private final Set<String> unknownSeen = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private void noteUnknown(String message) {
        String text = message == null ? "" : message.trim();
        if (text.isEmpty() || unknownSeen.size() >= 50 || !unknownSeen.add(text)) {
            return;
        }
        log.info("没认出来的 HIS 排班文案（记一次，可补进规则表）：{}", text);
    }

    // ───────────────────────── 班次与占用 ─────────────────────────

    /** 班次：起止时刻、是否夜班、岗后最短休息小时数。 */
    public record Shift(long id, String name, LocalTime start, LocalTime end, boolean night, double restHours) {

        LocalDateTime startAt(LocalDate date) {
            return LocalDateTime.of(date, start == null ? LocalTime.MIN : start);
        }

        LocalDateTime endAt(LocalDate date) {
            if (start == null || end == null) {
                return null;
            }
            // 跨零点（结束不晚于开始）的结束点算次日
            return end.isAfter(start) ? LocalDateTime.of(date, end) : LocalDateTime.of(date.plusDays(1), end);
        }

        LocalDateTime freeFrom(LocalDate date) {
            LocalDateTime end = endAt(date);
            return end == null ? null : end.plusMinutes(Math.round(restHours * 60));
        }
    }

    /** 一条已占的时段。带单元归属：连续夜班上限是按单元规则算的，全院行和科室行不能混着数。 */
    public record Busy(LocalDate date, String label, LocalDateTime from, LocalDateTime to,
                       boolean night, double restHours, int orgType, long orgId) {
    }

    /** 某科室某天前后一天的占用快照。 */
    public final class Day {

        private final LocalDate date;
        private final long deptId;
        private final Map<Long, List<Busy>> byEmployee;
        private final long loadedAt;

        private Day(LocalDate date, long deptId, Map<Long, List<Busy>> byEmployee) {
            this.date = date;
            this.deptId = deptId;
            this.byEmployee = byEmployee;
            this.loadedAt = System.currentTimeMillis();
        }

        /**
         * 这个人这个班次能不能排。
         *
         * @return null 表示可以排；否则是不能排的原因（人话，直接进日志/看板）
         */
        public String blockedBy(long employeeId, long shiftId) {
            Shift cand = shift(shiftId);
            List<Busy> rows = byEmployee.get(employeeId);
            // 班次目录没拉到时不做判断：宁可让 HIS 判，也不拿猜出来的时段误拦
            if (cand == null || cand.start() == null || cand.end() == null || rows == null || rows.isEmpty()) {
                return null;
            }
            LocalDateTime cFrom = cand.startAt(date);
            LocalDateTime cTo = cand.endAt(date);
            for (Busy b : rows) {
                if (b.from().isBefore(cTo) && b.to().isAfter(cFrom)) {
                    return "已排「" + b.label() + " " + hhmm(b.date(), b.from(), b.to()) + "」，时段重叠";
                }
                // 岗后休息只压「夜班之后的班」：同一天夜班之前上的白班不算（HIS 也只比后一个日期）
                if (b.night() && b.restHours() > 0 && b.date().isBefore(date)) {
                    LocalDateTime free = b.to().plusMinutes(Math.round(b.restHours() * 60));
                    if (cFrom.isBefore(free)) {
                        return "上一班「" + b.label() + "」要休到 " + text(free)
                                + "（岗后最短休息 " + num(b.restHours()) + " 小时）";
                    }
                }
                if (cand.night() && cand.restHours() > 0 && b.from().isAfter(cFrom)) {
                    LocalDateTime free = cTo.plusMinutes(Math.round(cand.restHours() * 60));
                    if (b.from().isBefore(free)) {
                        return "排了「" + cand.name() + "」要休到 " + text(free)
                                + "，撞上「" + b.label() + "」";
                    }
                }
            }
            // 连续夜班上限：只有这次排的也是夜班、且本单元配了上限时才判（HIS 口径一致）
            if (cand.night()) {
                int limit = nightLimit(ORG_DEPT, deptId, STAFF_DOCTOR, shiftId);
                if (limit > 0) {
                    int streak = nightStreak(rows, ORG_DEPT, deptId);
                    if (streak > limit) {
                        return "截至 " + date + " 已连续排夜班 " + streak + " 天，超过上限 " + limit
                                + " 天：这段时间里至少要有一天白班或休息";
                    }
                }
            }
            return null;
        }

        /**
         * 这个人在这条单元里，把「本日这次排班」算进去，一共连了几个夜班。
         *
         * <p>HIS 的算法就是「本日算 1，往前数连续、再往后数连续」（{@code streakOf}）。
         * 本日这次还没写进 HIS，所以不能要求快照里已经有今天的夜班。
         */
        private int nightStreak(List<Busy> rows, int orgType, long orgId) {
            Set<LocalDate> nights = new HashSet<>();
            for (Busy b : rows) {
                if (b.night() && b.orgType() == orgType && b.orgId() == orgId) {
                    nights.add(b.date());
                }
            }
            int streak = 1;
            LocalDate cur = date.minusDays(1);
            while (nights.contains(cur)) {
                streak++;
                cur = cur.minusDays(1);
            }
            cur = date.plusDays(1);
            while (nights.contains(cur)) {
                streak++;
                cur = cur.plusDays(1);
            }
            return streak;
        }

        public boolean fits(long employeeId, long shiftId) {
            return blockedBy(employeeId, shiftId) == null;
        }

        /** 自己刚写成功的班也要记进来：同一轮里后面给同一个人排别的班，得看得见这一条。 */
        public void markBusy(long employeeId, long shiftId) {
            Shift s = shift(shiftId);
            if (s == null) {
                return;
            }
            LocalDateTime from = s.startAt(date);
            LocalDateTime to = s.endAt(date);
            if (to == null) {
                return;
            }
            byEmployee.computeIfAbsent(employeeId, k -> new ArrayList<>())
                    .add(new Busy(date, s.name(), from, to, s.night(), s.restHours(), ORG_DEPT, deptId));
        }
    }

    /**
     * 取某科室某天前后一天的占用快照（含全院单元的总值班行）。
     *
     * <p>读取人给一串候选：谁先读得动就用谁。门诊链路的读取账号是收费岗，排班页不一定给它看，
     * 这时会退到医院排班岗；一个都读不动就返回 null，调用方退回到「让 HIS 自己判」。
     */
    public Day day(List<RoleSession> readers, long deptId, LocalDate date) {
        // 键里带读取人：不同岗位的数据范围不同，别人读不到的班不能当成「这个人有空」
        String key = who(readers) + "|" + deptId + "|" + date;
        synchronized (cache) {
            Day hit = cache.get(key);
            if (hit != null && System.currentTimeMillis() - hit.loadedAt < TTL_MS) {
                return hit;
            }
        }
        Day loaded = load(readers, deptId, date);
        if (loaded == null) {
            return null;
        }
        synchronized (cache) {
            if (cache.size() > CACHE_LIMIT) {
                cache.clear();
            }
            cache.put(key, loaded);
        }
        return loaded;
    }

    private static String who(List<RoleSession> readers) {
        if (readers == null || readers.isEmpty() || readers.get(0) == null) {
            return "-";
        }
        RoleSession r = readers.get(0);
        return r.roleCode() + "@" + r.deptId() + "#" + r.realName();
    }

    private Day load(List<RoleSession> readers, long deptId, LocalDate date) {
        if (readers == null || readers.isEmpty()) {
            return null;
        }
        // 窗口往前带 3 天：连续夜班上限要数「前后各几天」，只看 ±1 天数不出第 3 个夜班
        String from = date.minusDays(WINDOW_DAYS).toString();
        String to = date.plusDays(WINDOW_DAYS).toString();
        for (RoleSession reader : readers) {
            if (reader == null || reader.token() == null || reader.token().isBlank()) {
                continue;
            }
            Map<Long, List<Busy>> byEmployee = new HashMap<>();
            // 本科室的班：门诊出诊、科室在岗、急诊值班
            if (!collect(reader, ORG_DEPT, deptId, from, to, byEmployee)) {
                continue;
            }
            // 全院单元的总值班：dept_id=0，按科室查不到
            collect(reader, ORG_HOSPITAL, 0, from, to, byEmployee);
            return new Day(date, deptId, byEmployee);
        }
        // 读不动就只提示一次：一个科室几十个日期，逐条 WARN 会把真要看的日志冲掉
        if (warnedDepts.add(deptId + "#" + who(readers))) {
            log.warn("读不到科室 {} 的排班占用（读取人 {} 均无权限），这些日期不做预判，等 HIS 自己判",
                    deptId, who(readers));
        } else {
            log.debug("读不到科室 {} {} 的排班占用", deptId, date);
        }
        return null;
    }

    private boolean collect(RoleSession reader, int orgType, long orgId, String from, String to,
                            Map<Long, List<Busy>> out) {
        for (int page = 1; page <= MAX_PAGES; page++) {
            ObjectNode q = http.mapper().createObjectNode();
            q.put("orgType", orgType);
            if (orgType == ORG_DEPT) {
                q.put("orgId", orgId);
                q.put("deptId", orgId);
            }
            q.put("startDate", from);
            q.put("endDate", to);
            q.put("staffType", STAFF_DOCTOR);
            q.put("dutyStatus", DUTY_WORK);
            q.put("pageNum", page);
            q.put("pageSize", PAGE_SIZE);
            CallResult r = http.post("/system/staffSchedule/listPage", reader.token(), q.toString());
            if (r.bizCode() != 200) {
                log.debug("读排班占用失败（{} 单元 {} {}）：{} {}", reader.realName(), orgType, orgId,
                        r.bizCode(), r.message());
                return false;
            }
            JsonNode records = r.data().path("records");
            if (!records.isArray() || records.isEmpty()) {
                return true;
            }
            for (JsonNode n : records) {
                Busy busy = toBusy(n, orgType, orgId);
                if (busy != null) {
                    out.computeIfAbsent(n.path("employeeId").asLong(0), k -> new ArrayList<>()).add(busy);
                }
            }
            if (records.size() < PAGE_SIZE) {
                return true;
            }
        }
        return true;
    }

    private Busy toBusy(JsonNode n, int orgType, long orgId) {
        long employeeId = n.path("employeeId").asLong(0);
        String dateText = n.path("scheduleDate").asText("");
        if (employeeId <= 0 || dateText.isBlank()) {
            return null;
        }
        LocalDate date;
        try {
            date = LocalDate.parse(dateText);
        } catch (Exception e) {
            return null;
        }
        long shiftId = n.path("shiftId").asLong(0);
        Shift shift = shift(shiftId);
        LocalTime start = parseTime(n.path("startTime").asText(""));
        LocalTime end = parseTime(n.path("endTime").asText(""));
        String label = n.path("shiftName").asText("");
        if (label.isBlank() && shift != null) {
            label = shift.name();
        }
        if (label.isBlank()) {
            label = "在岗";
        }
        if (start == null || end == null) {
            // 行上没有时间：只能靠班次目录补
            if (shift == null || shift.start() == null || shift.end() == null) {
                return null;
            }
            start = shift.start();
            end = shift.end();
        }
        LocalDateTime from = LocalDateTime.of(date, start);
        LocalDateTime to = end.isAfter(start) ? LocalDateTime.of(date, end) : LocalDateTime.of(date.plusDays(1), end);
        boolean night = shift != null ? shift.night() : !end.isAfter(start);
        double rest = shift == null ? 0 : shift.restHours();
        return new Busy(date, label, from, to, night, rest, orgType, orgId);
    }

    /** 连续夜班上限：按「单元 + 岗位类别」拉一次规则表，按班次取（具体班次优先，班次 0 兜底）。 */
    private int nightLimit(int orgType, long orgId, int staffType, long shiftId) {
        String base = orgType + "|" + orgId + "|" + staffType + "|";
        Map<String, Integer> table = nightLimits;
        if (table == null) {
            table = loadNightLimitsOnce();
        }
        Integer exact = table.get(base + shiftId);
        if (exact != null) {
            return exact;
        }
        Integer common = table.get(base + 0L);
        return common == null ? 0 : common;
    }

    private synchronized Map<String, Integer> loadNightLimitsOnce() {
        if (nightLimits != null) {
            return nightLimits;
        }
        Map<String, Integer> out = new HashMap<>();
        // 规则表是静态配置，一次拉全（百来条）。读取人一般只有排班/医务岗能看，
        // 一个都读不到就当没这条规则：不能因为读不到规则表把排班挡住
        List<RoleSession> readers = ruleReaders();
        for (RoleSession reader : readers) {
            if (reader == null || reader.token() == null || reader.token().isBlank()) {
                continue;
            }
            boolean any = false;
            for (int page = 1; page <= MAX_PAGES; page++) {
                ObjectNode q = http.mapper().createObjectNode();
                q.put("pageNum", page);
                q.put("pageSize", PAGE_SIZE);
                CallResult r = http.post("/system/staffPlanRule/listPage", reader.token(), q.toString());
                if (r.bizCode() != 200) {
                    break;
                }
                any = true;
                JsonNode records = r.data().path("records");
                for (JsonNode n : records) {
                    if (n.path("status").asInt(1) != 1) {
                        continue;
                    }
                    int limit = n.path("maxConsecutiveNightDays").asInt(0);
                    if (limit <= 0) {
                        continue;
                    }
                    String key = n.path("orgType").asInt(0) + "|" + n.path("orgId").asLong(0)
                            + "|" + n.path("staffType").asInt(0) + "|" + n.path("shiftId").asLong(0);
                    out.merge(key, limit, Math::max);
                }
                if (!records.isArray() || records.size() < PAGE_SIZE) {
                    break;
                }
            }
            if (any) {
                log.info("连续夜班上限：读到 {} 条单元规则", out.size());
                break;
            }
        }
        if (out.isEmpty() && !readers.isEmpty() && rulesQuiet.compareAndSet(false, true)) {
            log.info("连续夜班上限：现有读取人（{}）都看不到规则表，这项预判先不做，交给 HIS 判",
                    who(readers));
        }
        nightLimits = out;
        return out;
    }

    /** 班次目录：一次拉全量，之后按 id 取。 */
    private Shift shift(long shiftId) {
        if (shiftId <= 0) {
            return null;
        }
        Map<Long, Shift> book = shifts;
        if (book == null) {
            book = loadShifts();
        }
        return book.get(shiftId);
    }

    /** 预热班次目录（启动时调一次，省掉首次写班时的一次读）。 */
    public void warmUp() {
        if (shifts == null) {
            loadShifts();
        }
        if (nightLimits == null) {
            // 规则表一起预热：第一次撞到夜班再拉，会让那一条排班白等一次 HTTP
            try {
                loadNightLimitsOnce();
            } catch (Exception e) {
                log.debug("预热单元规则失败：{}", e.getMessage());
                nightLimits = new HashMap<>();
            }
        }
    }

    private synchronized Map<Long, Shift> loadShifts() {
        if (shifts != null) {
            return shifts;
        }
        Map<Long, Shift> book = new HashMap<>();
        List<RoleSession> readers = shiftReaders;
        if (readers.isEmpty()) {
            shifts = book;
            return book;
        }
        // 班次字典挂在 /shift 下，用管理员登录态能读（排班员只读得到本科室的班次）
        for (RoleSession reader : readers) {
            for (int page = 1; page <= MAX_PAGES; page++) {
                ObjectNode q = http.mapper().createObjectNode();
                q.put("pageNum", page);
                q.put("pageSize", PAGE_SIZE);
                CallResult r = http.post("/shift/listPage", reader.token(), q.toString());
                if (r.bizCode() != 200) {
                    log.debug("读班次字典失败（{}）：{} {}", reader.realName(), r.bizCode(), r.message());
                    break;
                }
                JsonNode records = r.data().path("records");
                if (!records.isArray() || records.isEmpty()) {
                    break;
                }
                for (JsonNode n : records) {
                    long id = n.path("id").asLong(0);
                    if (id <= 0) {
                        continue;
                    }
                    double rest = n.path("needRestHours").isNumber()
                            ? n.path("needRestHours").asDouble() : 0;
                    book.put(id, new Shift(id, n.path("shiftName").asText(""),
                            parseTime(n.path("startTime").asText("")),
                            parseTime(n.path("endTime").asText("")),
                            n.path("isNight").asInt(0) == 1, rest));
                }
                if (records.size() < PAGE_SIZE) {
                    break;
                }
            }
            if (!book.isEmpty()) {
                log.info("班次字典：{} 条（含夜班标记与岗后休息时长）", book.size());
                break;
            }
        }
        shifts = book;
        return book;
    }

    /** 读班次字典用的会话：外部注入的读取人优先，没有就跳过（判断退化为「让 HIS 判」）。 */
    private List<RoleSession> shiftReaders = List.of();

    public void setShiftReaders(List<RoleSession> readers) {
        this.shiftReaders = readers == null ? List.of() : readers.stream()
                .filter(s -> s != null && s.token() != null && !s.token().isBlank())
                .toList();
    }

    /**
     * 读单元规则表的账号。
     *
     * <p>规则表要 staff:planRule:list，科室排班员没有；不单独给一个，连续夜班上限就永远读不到数。
     */
    private volatile RoleSession ruleReader;

    public void setRuleReader(RoleSession reader) {
        this.ruleReader = reader;
        this.nightLimits = null;
        this.rulesQuiet.set(false);
    }

    /** 读规则用的候选账号：专职账号优先，其次排班那批。 */
    private List<RoleSession> ruleReaders() {
        List<RoleSession> out = new ArrayList<>(shiftReaders.size() + 1);
        RoleSession r = ruleReader;
        if (r != null && r.token() != null && !r.token().isBlank()) {
            out.add(r);
        }
        out.addAll(shiftReaders);
        return out;
    }

    // ───────────────────────── 小工具 ─────────────────────────

    private static LocalTime parseTime(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String t = text.trim();
        try {
            if (t.length() >= 5) {
                return LocalTime.parse(t.substring(0, 5));
            }
            return LocalTime.parse(t);
        } catch (Exception e) {
            return null;
        }
    }

    private static String hhmm(LocalDate date, LocalDateTime from, LocalDateTime to) {
        String start = from.toLocalTime().toString();
        String end = to.toLocalTime().toString();
        if (!to.toLocalDate().equals(date)) {
            return start + "~次日" + end;
        }
        return start + "~" + end;
    }

    private static String text(LocalDateTime t) {
        return t.toLocalDate() + " " + t.toLocalTime().toString();
    }

    private static String num(double v) {
        return v == Math.rint(v) ? String.valueOf((long) v) : String.valueOf(v);
    }
}