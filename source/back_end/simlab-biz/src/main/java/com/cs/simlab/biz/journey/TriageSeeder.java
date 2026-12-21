package com.cs.simlab.biz.journey;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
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

/**
 * 门诊分诊班的补排：开诊前发现「这个科今天没有分诊护士上班」，就当场排一个上去。
 *
 * <p>真实门诊这么走：护理部先在门诊单元排班（护理主班/白班），排完提交、科护士长审核发布，
 * 分诊台第二天照着这张表上班。仿真里排班是一周一周铺的，漏一天、或者某个科室当周全排成休息，
 * 第二天这个科就没有分诊护士——挂号挂得进去，签到没人接。补的就是这一格：
 * 用本科室护士长的账号，给门诊单元补一条今天的白班，走完提交 + 审核发布，让周矩阵里真有「上班」格。
 *
 * <p>只碰门诊单元（unitType=2），不动病区：病区排班是另一套人力模型，这里改了会打乱夜班连续性。
 */
public final class TriageSeeder {

    private static final Logger log = LoggerFactory.getLogger(TriageSeeder.class);

    /** 门诊单元类型：与 NurseScheduleUnitTypeEnum 的「门诊」一致。 */
    private static final int UNIT_TYPE_OUTPATIENT = 2;

    /** 上班（StaffDutyStatusEnum 1）。 */
    private static final int DUTY_ON = 1;

    /** 门诊补班的班次名优先级：分诊台常规是主班/白班，按配置里的名称命中。 */
    private static final List<String> PREFERRED_SHIFTS = List.of("护理主班", "护理白班", "白班", "日班");

    private final BizSimProperties props;
    private final JsonHttp http;

    public TriageSeeder(BizSimProperties props, JsonHttp http) {
        this.props = props;
        this.http = http;
    }

    /** 补班结果：补上了谁、用的什么班、失败原因。 */
    public record Result(boolean ok, long employeeId, String nurseName, String shiftName, String message) {
    }

    /**
     * 整周补班结果：本周原来几天没人、补了哪几天、补完几天有人。
     *
     * <p>门诊分诊是「一个科一张周表」，用户的口径是整周一次排完、之后每天只核对；
     * 所以补班也按周走：把这周缺的格子一次补齐，而不是每天临时补一格。
     */
    public record WeekResult(boolean ok, int coveredBefore, int coveredAfter, List<String> filledDays,
                             String shiftName, String message) {
    }

    /**
     * 给一个门诊科室补今天的白班。
     *
     * @param head 本科室护士长会话（没有护士长就没法补：跨科排班会被 HIS 按数据范围拒）
     */
    public Result seed(RoleSession head, long deptId, LocalDate date) {
        return seed(head, null, deptId, date);
    }

    /**
     * 给一个门诊科室补今天的白班。
     *
     * @param head    本科室护士长会话（没有护士长就没法补：跨科排班会被 HIS 按数据范围拒）
     * @param auditor 审核发布用会话（病区护士长 10021 没有审核权，须科护士长 10040 / 护理部主任 10039）；
     *                为空时退回护士长自己的会话
     */
    public Result seed(RoleSession head, RoleSession auditor, long deptId, LocalDate date) {
        if (head == null) {
            return new Result(false, 0, "", "", "没有本科室护士长账号");
        }
        LocalDate monday = date.minusDays(date.getDayOfWeek().getValue() - 1L);
        ObjectNode q = http.mapper().createObjectNode();
        q.put("unitType", UNIT_TYPE_OUTPATIENT);
        q.put("wardId", deptId);
        q.put("weekStart", monday.toString());
        CallResult r = http.post("/nursing/schedule/weekMatrix", head.token(), q.toString());
        if (r.bizCode() != 200) {
            return new Result(false, 0, "", "", "读周矩阵失败：" + r.message());
        }
        JsonNode data = r.data();

        JsonNode shift = pickShift(data.path("shifts"));
        if (shift == null) {
            return new Result(false, 0, "", "", "门诊单元没有白班类班次可排");
        }
        long shiftId = shift.path("shiftId").asLong(0);
        String shiftName = shift.path("shiftName").asText("");

        long nurseId = pickNurse(data.path("nurses"), data.path("cells"), date);
        if (nurseId <= 0) {
            return new Result(false, 0, "", shiftName, "本科室没有可排的护理人员");
        }

        ObjectNode body = http.mapper().createObjectNode();
        body.put("unitType", UNIT_TYPE_OUTPATIENT);
        body.put("wardId", deptId);
        body.put("scheduleStatus", DUTY_ON);
        body.put("shiftId", shiftId);
        ArrayNode dates = body.putArray("scheduleDates");
        dates.add(date.toString());
        ArrayNode items = body.putArray("items");
        items.addObject().put("employeeId", nurseId);
        body.put("remark", "开诊前补分诊班（仿真）");
        CallResult w = http.post("/nursing/schedule/batchUpsert", head.token(), body.toString());
        if (w.bizCode() != 200) {
            return new Result(false, nurseId, "", shiftName, "补班被拒：" + w.message());
        }

        // 补完只是草稿，得走提交 + 审核发布，周矩阵才会把它当「上班」格
        String submit = weekAction("/nursing/schedule/submitWeek", head, deptId, monday);
        String audit = weekAction("/nursing/schedule/auditWeek", auditor != null ? auditor : head, deptId, monday);
        String name = nurseNameOf(data.path("nurses"), nurseId);
        log.info("门诊补分诊班：科室 {} 补 {}（{}）→ 提交 {} / 发布 {}", deptId, name, shiftName, submit, audit);
        return new Result(true, nurseId, name, shiftName, submit + " / " + audit);
    }

    /**
     * 整周补齐：把这周「一整天没有任何人上班」的日子，各补一个白班，然后统一提交 + 审核发布。
     *
     * <p>为什么按周：门诊分诊排班在 HIS 里就是周一格到周日格，一天一格地补，补完这周还有 6 天空着，
     * 明天启动又得重来一遍；按周一次补齐，之后就只剩「每天核一眼今天在不在岗」。
     *
     * <p>幂等：已经有上班格的日子一律不动，所以每天启动重复调用只会补真正缺的日子。
     *
     * @param head      本科室护士长会话（写班 + 提交）
     * @param auditor   审核发布会话（科护士长/护理部主任；为空退回护士长）
     * @param weekStart 本周周一（不是周一也按周一对齐）
     */
    public WeekResult seedWeek(RoleSession head, RoleSession auditor, long deptId, LocalDate weekStart) {
        if (head == null) {
            return new WeekResult(false, 0, 0, List.of(), "", "没有本科室护士长账号");
        }
        LocalDate monday = weekStart.minusDays(weekStart.getDayOfWeek().getValue() - 1L);
        ObjectNode q = http.mapper().createObjectNode();
        q.put("unitType", UNIT_TYPE_OUTPATIENT);
        q.put("wardId", deptId);
        q.put("weekStart", monday.toString());
        CallResult r = http.post("/nursing/schedule/weekMatrix", head.token(), q.toString());
        if (r.bizCode() != 200) {
            return new WeekResult(false, 0, 0, List.of(), "", "读周矩阵失败：" + r.message());
        }
        JsonNode data = r.data();
        JsonNode shift = pickShift(data.path("shifts"));
        if (shift == null) {
            return new WeekResult(false, 0, 0, List.of(), "", "门诊单元没有白班类班次可排");
        }
        long shiftId = shift.path("shiftId").asLong(0);
        String shiftName = shift.path("shiftName").asText("");
        JsonNode nurses = data.path("nurses");
        JsonNode cells = data.path("cells");
        int coveredBefore = countCoveredDays(cells, monday, monday.plusDays(6));
        if (coveredBefore >= 7) {
            return new WeekResult(true, 7, 7, List.of(), shiftName, "本周 7 天都有人在岗，未改动");
        }
        List<String> filled = new ArrayList<>();
        List<Long> busyAll = new ArrayList<>();
        String lastError = "";
        for (int i = 0; i < 7; i++) {
            LocalDate date = monday.plusDays(i);
            // 只判这一天：整周区间里「别处有人」不算这天有人，否则一周只有周一排了班就会判成整周都满
            if (countCoveredDays(cells, date, date) > 0) {
                continue;
            }
            long nurseId = pickIdleNurse(nurses, cells, date, busyAll);
            if (nurseId <= 0) {
                lastError = "本科室没有可排的护理人员";
                break;
            }
            ObjectNode body = http.mapper().createObjectNode();
            body.put("unitType", UNIT_TYPE_OUTPATIENT);
            body.put("wardId", deptId);
            body.put("scheduleStatus", DUTY_ON);
            body.put("shiftId", shiftId);
            ArrayNode dates = body.putArray("scheduleDates");
            dates.add(date.toString());
            ArrayNode items = body.putArray("items");
            items.addObject().put("employeeId", nurseId);
            body.put("remark", "门诊整周铺班（仿真）");
            CallResult w = http.post("/nursing/schedule/batchUpsert", head.token(), body.toString());
            if (w.bizCode() != 200) {
                lastError = "排 " + date + " 被拒：" + w.message();
                log.warn("门诊整周铺班：科室 {} {} 补班被拒：{}", deptId, date, w.message());
                continue;
            }
            filled.add(date.toString());
            busyAll.add(nurseId);
        }
        if (filled.isEmpty()) {
            return new WeekResult(false, coveredBefore, coveredBefore, filled, shiftName,
                    "没有补进任何一天：" + lastError);
        }
        String submit = weekAction("/nursing/schedule/submitWeek", head, deptId, monday);
        String audit = weekAction("/nursing/schedule/auditWeek", auditor != null ? auditor : head, deptId, monday);
        int coveredAfter = countCoveredDays(reReadCells(head, deptId, monday), monday, monday.plusDays(6));
        log.info("门诊整周铺班：科室 {} 补 {} 天（{} 人）→ 覆盖 {} → {} 天，提交 {} / 发布 {}",
                deptId, filled.size(), busyAll.size(), coveredBefore, coveredAfter, submit, audit);
        return new WeekResult(coveredAfter > coveredBefore, coveredBefore, coveredAfter, filled, shiftName,
                submit + " / " + audit);
    }

    /** 重读一次周矩阵的格子（补完要按数据库现状算覆盖，不能拿补前的快照）。 */
    private JsonNode reReadCells(RoleSession head, long deptId, LocalDate monday) {
        ObjectNode q = http.mapper().createObjectNode();
        q.put("unitType", UNIT_TYPE_OUTPATIENT);
        q.put("wardId", deptId);
        q.put("weekStart", monday.toString());
        CallResult r = http.post("/nursing/schedule/weekMatrix", head.token(), q.toString());
        if (r.bizCode() != 200 || r.data() == null) {
            return null;
        }
        return r.data().path("cells");
    }

    /** 这一段日期里「有已发布在岗格」的天数；to 为空时只算 from 当天（避免区间误判）。 */
    private int countCoveredDays(JsonNode cells, LocalDate from, LocalDate to) {
        LocalDate end = to == null ? from : to;
        List<LocalDate> covered = new ArrayList<>();
        if (cells != null && cells.isArray()) {
            for (JsonNode c : cells) {
                if (c.path("scheduleStatus").asInt(0) != DUTY_ON) {
                    continue;
                }
                int publish = c.path("publishStatus").asInt(-1);
                if (publish != 2 && publish != 4) {
                    continue;
                }
                String d = c.path("scheduleDate").asText("");
                if (d.length() < 10) {
                    continue;
                }
                try {
                    LocalDate day = LocalDate.parse(d.substring(0, 10));
                    if (!day.isBefore(from) && !day.isAfter(end) && !covered.contains(day)) {
                        covered.add(day);
                    }
                } catch (Exception ignored) {
                    // 日期格式异常的行直接跳过
                }
            }
        }
        return covered.size();
    }

    /**
     * 挑一个当天能上班、且本周排得最少的护士。
     *
     * <p>只按「当天没人上班」挑，容易整周都是同一个护士连上 7 天；这里按本周已排班天数升序、
     * 再按当天是否已排过滤，让几个护士轮着上，看起来才像真排班。
     */
    private long pickIdleNurse(JsonNode nurses, JsonNode cells, LocalDate date, List<Long> alreadyPicked) {
        if (nurses == null || !nurses.isArray() || nurses.isEmpty()) {
            return 0;
        }
        Map<Long, Integer> weekLoad = new LinkedHashMap<>();
        Set<Long> busyToday = new LinkedHashSet<>();
        String want = date.toString();
        if (cells != null && cells.isArray()) {
            for (JsonNode c : cells) {
                long emp = c.path("employeeId").asLong(0);
                if (emp <= 0 || c.path("scheduleStatus").asInt(0) != DUTY_ON) {
                    continue;
                }
                String d = c.path("scheduleDate").asText("");
                weekLoad.merge(emp, 1, Integer::sum);
                if (d.length() >= 10 && want.equals(d.substring(0, 10))) {
                    busyToday.add(emp);
                }
            }
        }
        long best = 0;
        int bestLoad = Integer.MAX_VALUE;
        for (JsonNode n : nurses) {
            long id = n.path("employeeId").asLong(0);
            if (id <= 0 || busyToday.contains(id)) {
                continue;
            }
            int load = weekLoad.getOrDefault(id, 0) + (alreadyPicked.contains(id) ? 1 : 0);
            if (load < bestLoad) {
                bestLoad = load;
                best = id;
            }
        }
        return best;
    }

    /** 挑一个白班类班次：优先按配置的班次名配，其次取第一个非夜班。 */
    private JsonNode pickShift(JsonNode shifts) {
        if (shifts == null || !shifts.isArray() || shifts.isEmpty()) {
            return null;
        }
        JsonNode fallback = null;
        for (JsonNode s : shifts) {
            if (s.path("night").asBoolean(false)) {
                continue;
            }
            if (fallback == null) {
                fallback = s;
            }
            String name = s.path("shiftName").asText("").replace("[", "").replace("]", "").trim();
            for (String want : PREFERRED_SHIFTS) {
                if (name.equals(want)) {
                    return s;
                }
            }
        }
        return fallback;
    }

    /** 挑一个今天还没排上班的护士（已休息/未排都行，排了班的就别重复占人）。 */
    private long pickNurse(JsonNode nurses, JsonNode cells, LocalDate date) {
        if (nurses == null || !nurses.isArray() || nurses.isEmpty()) {
            return 0;
        }
        List<Long> busy = new ArrayList<>();
        String want = date.toString();
        if (cells != null && cells.isArray()) {
            for (JsonNode c : cells) {
                String d = c.path("scheduleDate").asText("");
                if (d.length() >= 10 && want.equals(d.substring(0, 10)) && c.path("scheduleStatus").asInt(0) == DUTY_ON) {
                    busy.add(c.path("employeeId").asLong(0));
                }
            }
        }
        for (JsonNode n : nurses) {
            long id = n.path("employeeId").asLong(0);
            if (id > 0 && !busy.contains(id)) {
                return id;
            }
        }
        // 全都已经上班了：那本来就有分诊护士，不用补
        return 0;
    }

    private String nurseNameOf(JsonNode nurses, long employeeId) {
        if (nurses != null && nurses.isArray()) {
            for (JsonNode n : nurses) {
                if (n.path("employeeId").asLong(0) == employeeId) {
                    return n.path("nurseName").asText("");
                }
            }
        }
        return "";
    }

    private String weekAction(String path, RoleSession s, long deptId, LocalDate weekStart) {
        ObjectNode body = http.mapper().createObjectNode();
        body.put("unitType", UNIT_TYPE_OUTPATIENT);
        body.put("wardId", deptId);
        body.put("weekStart", weekStart.toString());
        CallResult r = http.post(path, s.token(), body.toString());
        if (r.bizCode() == 200) {
            return "成功";
        }
        // 「没有草稿可提交」说明这周早就提交过了，属于幂等命中
        String msg = r.message() == null ? "" : r.message();
        return msg.contains("草稿") ? "已提交过" : "失败：" + msg;
    }

    /** 供就绪清单展示用：本方法是否被配置允许。 */
    public boolean enabled() {
        return props.getJourney().isReadinessSeedClinic();
    }

    /** 单次开诊最多补几个科室（补班是写操作，别在启动时把护理部接口打满）。 */
    public int maxDepts() {
        return Math.max(0, props.getJourney().getReadinessSeedMaxDepts());
    }
}
