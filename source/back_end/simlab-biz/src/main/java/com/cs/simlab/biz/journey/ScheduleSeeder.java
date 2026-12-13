package com.cs.simlab.biz.journey;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 号源种子：当天没有可挂的号时，按「科室 × 医生 × 诊室」矩阵补排班并走完「提交→审核发布」。
 *
 * <p>为什么必须做这一步：HIS 的排班是人事行为，测试库往往只有上周或下周的排班，
 * 「今天」通常一条都没有。没有今天的号源，后面的挂号、签到、接诊整条链路全断，
 * 而且断得毫无提示——表现是「造数机空转」。所以造数机得自己把今天的门诊开起来。
 *
 * <p>多科室：号源按科室成组维护，排班也必须按科室写入，不能把全院的班都挂在同一个 dept_id 上
 * ——那样挂号页只有一个科室、分诊队列只有一条，仿真数据是假的。
 */
public final class ScheduleSeeder {

    private static final Logger log = LoggerFactory.getLogger(ScheduleSeeder.class);

    private final BizSimProperties props;
    private final JsonHttp http;
    /** 启动时从 HIS 花名册解析出的矩阵；为空时退回 yml 配置。 */
    private List<BizSimProperties.Journey.Dept> rosterDepts;
    /**
     * 按科室取本科室排班员；未注入时退回调用方传进来的单一排班员。
     *
     * <p>为什么必须按科室取：科室排班员是 data_scope=3，心内科的排班员给别的科室建班会被
     * HIS 判「科室不在当前岗位的数据范围内」。一名全院账号顶 42 个科，只会得到 41 条 500。
     */
    private java.util.function.LongFunction<RoleSession> deptScheduler;

    public void setDeptScheduler(java.util.function.LongFunction<RoleSession> deptScheduler) {
        this.deptScheduler = deptScheduler;
    }

    private RoleSession schedulerFor(long deptId, RoleSession fallback) {
        if (deptScheduler != null) {
            RoleSession s = deptScheduler.apply(deptId);
            if (s != null) {
                return s;
            }
        }
        return fallback;
    }

    /**
     * 有全院排班权限的岗位（医务调配员 10045，data_scope=1）。
     *
     * <p>科室排班员（10038）是 data_scope=3，排班页的「新增/提交」都带科室范围校验；
     * 拿他去给别的科室补班，HIS 直接回「无权新增该科室的排班」，全天的门诊就只剩他那一个科室
     * 能开诊——挂号页、预约分布全挤在一个科，看着就像造数只跑了一个诊室。
     */
    private volatile RoleSession hospitalScheduler;

    public ScheduleSeeder(BizSimProperties props, JsonHttp http) {
        this.props = props;
        this.http = http;
    }

    public void setRosterDepts(List<BizSimProperties.Journey.Dept> rosterDepts) {
        this.rosterDepts = rosterDepts;
    }

    public void setHospitalScheduler(RoleSession session) {
        this.hospitalScheduler = session;
    }

    /**
     * 写排班的候选人：先本科室排班员，再全院排班岗位，最后调用方给的兜底账号。
     *
     * <p>顺序反了就会像之前那样：全院那一个排班员给别的科建班，41 个科全被 HIS 判越权。
     */
    private List<RoleSession> writers(long deptId, RoleSession fallback) {
        List<RoleSession> out = new ArrayList<>(3);
        java.util.Set<String> tokens = new java.util.HashSet<>();
        RoleSession dept = deptScheduler == null ? null : deptScheduler.apply(deptId);
        if (dept != null && dept.token() != null && !dept.token().isBlank() && tokens.add(dept.token())) {
            out.add(dept);
        }
        RoleSession wide = hospitalScheduler;
        if (wide != null && wide.token() != null && !wide.token().isBlank() && tokens.add(wide.token())) {
            out.add(wide);
        }
        if (fallback != null && fallback.token() != null && !fallback.token().isBlank() && tokens.add(fallback.token())) {
            out.add(fallback);
        }
        return out;
    }

    /** 同一个写请求按候选人依次试：HIS 按登录岗位判数据范围，换个人可能就过了。 */
    private CallResult postAsWriters(List<RoleSession> writers, String path, String body) {
        CallResult last = null;
        for (RoleSession w : writers) {
            last = http.post(path, w.token(), body);
            if (last.bizCode() == 200) {
                return last;
            }
        }
        return last;
    }

    /** 一个出诊单元：科室 + 医生 + 诊室 + 号源数（配置里的 depts[].clinics[] 摊平后的视图）。 */
    public record Plan(long deptId, String deptName, long doctorId, String doctorName,
                       long roomId, String roomName, int totalSource) {
    }

    /** 某天某个出诊单元实际排的班次：同一个医生一天只排一个窗口，AM/PM/全天按天轮换。 */
    private record Duty(Plan plan, long shiftId, String startTime, String endTime, int totalSource,
                        long roomId, String roomName) {
    }

    /** 门诊班次主键（biz_shift）：上午 08:00-12:00、下午 14:00-17:30、全天 08:00-17:00。 */
    private static final long SHIFT_AM = 890000000000000001L;
    private static final long SHIFT_PM = 890000000000000002L;
    private static final long SHIFT_FULL = 890000000000000003L;

    /** 科室诊室（HIS 主数据）：一个诊室同一时段只能排一名医生，多名医生出诊必须分开诊室。 */
    public record Room(long id, String name) {
    }

    /** 某科室某天已有排班的一行（只取排班互斥判断要用的字段）。 */
    private record Existing(long id, long doctorId, long roomId, String start, String end, int publishStatus) {
    }

    private Map<Long, List<Room>> deptRooms = Map.of();

    /** 摊平排班矩阵；没配 depts 时退回单科室 clinics / 单医生配置。 */
    public List<Plan> plans() {
        List<Plan> out = new ArrayList<>();
        BizSimProperties.Journey cfg = props.getJourney();
        List<BizSimProperties.Journey.Dept> depts = rosterDepts == null || rosterDepts.isEmpty()
                ? cfg.getDepts() : rosterDepts;
        for (BizSimProperties.Journey.Dept d : depts) {
            String deptName = d.getName() == null ? "" : d.getName();
            for (BizSimProperties.Journey.Clinic c : d.getClinics()) {
                long deptId = c.getDeptId() != null ? c.getDeptId() : d.getId();
                String name = c.getDeptName() != null && !c.getDeptName().isBlank() ? c.getDeptName() : deptName;
                out.add(new Plan(deptId, name,
                        c.getDoctorId() == null ? 0 : c.getDoctorId(), c.getDoctorName(),
                        c.getRoomId() == null ? 0 : c.getRoomId(), c.getRoomName(),
                        c.getTotalSource() == null || c.getTotalSource() <= 0 ? cfg.getTotalSource() : c.getTotalSource()));
            }
        }
        if (!out.isEmpty()) {
            return out;
        }
        List<BizSimProperties.Journey.Clinic> clinics = cfg.getClinics();
        if (clinics.isEmpty()) {
            clinics = List.of(singleClinic(cfg));
        }
        for (BizSimProperties.Journey.Clinic c : clinics) {
            long deptId = c.getDeptId() != null ? c.getDeptId() : cfg.getDeptId();
            out.add(new Plan(deptId, c.getDeptName() == null ? cfg.getDeptName() : c.getDeptName(),
                    c.getDoctorId() == null ? 0 : c.getDoctorId(), c.getDoctorName(),
                    c.getRoomId() == null ? 0 : c.getRoomId(), c.getRoomName(),
                    c.getTotalSource() == null || c.getTotalSource() <= 0 ? cfg.getTotalSource() : c.getTotalSource()));
        }
        return out;
    }

    /** 号源打满时按「加号」补能：加号走的就是 HIS 的加号接口，号段余量同步摊开并留痕。 */
    public synchronized boolean topUpSource(RoleSession scheduler, RoleSession reader, LocalDate date) {
        int added = 0;
        for (Plan p : plans()) {
            long id = findSchedule(reader, p.deptId(), date, p.doctorId()).id();
            if (id <= 0) {
                continue;
            }
            // 单次加号上限 50（HIS 校验），补能按上限加，多补几次没有副作用
            int num = p.totalSource() <= 0 ? 50 : Math.min(50, p.totalSource());
            ObjectNode body = http.mapper().createObjectNode();
            body.put("scheduleId", id);
            body.put("addNum", num);
            body.put("reason", "仿真补号");
            CallResult r = postAsWriters(writers(p.deptId(), scheduler), "/schedule/addSource", body.toString());
            if (r.bizCode() == 200) {
                added += num;
            } else {
                log.warn("加号失败 {}：{} {}", p.doctorName(), r.bizCode(), r.message());
            }
        }
        if (added > 0) {
            log.info("当日号源不足，按加号补入 {} 个号源", added);
        }
        return added > 0;
    }

    /** 幂等：已有当天同科室同医生的排班就复用，不会重复写库。 */
    public synchronized void ensureTodaySchedule(RoleSession scheduler, RoleSession outpatient, RoleSession reader, LocalDate date) {
        int opened = 0;
        int planned = 0;
        for (Map.Entry<Long, List<Duty>> e : dutiesByDept(date).entrySet()) {
            planned += e.getValue().size();
            opened += seedDeptDay(scheduler, outpatient, reader, date, e.getKey(), e.getValue());
        }
        log.info("当天开诊单元 {} 个（计划 {} 个）", opened, planned);
    }

    /**
     * 铺排班窗口：从 from 起连续 days 天，每科每天按花名册轮转 2~4 名医生、分上午/下午/全天。
     *
     * <p>真实门诊是提前一周放号、每科多名医生分班出诊；只铺「当天 + 每科一名」会让挂号页
     * 每科只有一个医生、未来日期一条号都没有。这里按日期轮转医生与班次，同一医生一天只排一个窗口。
     */
    public synchronized void ensureWindowSchedule(RoleSession scheduler, RoleSession outpatient, RoleSession reader,
                                                  LocalDate from, int days) {
        int opened = 0;
        int planned = 0;
        for (int i = 0; i < Math.max(1, days); i++) {
            LocalDate date = from.plusDays(i);
            for (Map.Entry<Long, List<Duty>> e : dutiesByDept(date).entrySet()) {
                planned += e.getValue().size();
                opened += seedDeptDay(scheduler, outpatient, reader, date, e.getKey(), e.getValue());
            }
        }
        log.info("排班窗口 {}~{}：开诊单元 {} 个（计划 {} 个）",
                from, from.plusDays(Math.max(1, days) - 1), opened, planned);
    }

    /** 只补指定科室的班：号源低水位是按科室判断的，不要每次都把全院重排一遍。 */
    public synchronized void ensureTodaySchedule(RoleSession scheduler, RoleSession outpatient, RoleSession reader,
                                                 LocalDate date, long deptId) {
        int opened = seedDeptDay(scheduler, outpatient, reader, date, deptId,
                dutiesByDept(date).getOrDefault(deptId, List.of()));
        log.info("科室 {} 当天开诊单元 {} 个", deptId, opened);
    }

    /**
     * 铺一个科室一天：先读当天已有排班（医生的班复用、草稿补发布、诊室占用），
     * 再按班次×诊室找空位逐个落位；总值班/休息冲突被服务端拒掉就换下一位医生，不硬凑。
     */
    private int seedDeptDay(RoleSession scheduler, RoleSession outpatient, RoleSession reader,
                            LocalDate date, long deptId, List<Duty> duties) {
        List<Existing> rows = listDay(reader, deptId, date);
        List<Existing> occupied = new ArrayList<>();
        for (Existing row : rows) {
            if (row.publishStatus() == 2) {
                occupied.add(row);
            } else {
                submitAndPublish(deptId, scheduler, outpatient, row.id());
                occupied.add(new Existing(row.id(), row.doctorId(), row.roomId(),
                        row.start(), row.end(), 2));
            }
        }
        int opened = 0;
        for (Duty d : duties) {
            if (rows.stream().anyMatch(r -> r.doctorId() == d.plan().doctorId())) {
                opened++;
                continue;
            }
            boolean placed = false;
            // 首选班次被诊室占用时，按「班次 × 全部诊室」找空位；一个科 2~4 间诊室足够 2~4 名医生错开
            List<Room> rooms = deptRooms.getOrDefault(deptId, List.of(new Room(d.roomId(), d.roomName())));
            outer:
            for (long shiftId : new long[]{d.shiftId(), SHIFT_AM, SHIFT_PM, SHIFT_FULL}) {
                String start = shiftId == SHIFT_PM ? "14:00" : "08:00";
                String end = shiftId == SHIFT_AM ? "12:00" : shiftId == SHIFT_PM ? "17:30" : "17:00";
                for (Room room : rooms) {
                    if (roomBusy(occupied, room.id(), start, end)) {
                        continue;
                    }
                    Duty variant = new Duty(d.plan(), shiftId, start, end,
                            shiftId == SHIFT_FULL ? d.plan().totalSource() : Math.max(20, d.plan().totalSource() / 2),
                            room.id(), room.name());
                    if (seedOne(scheduler, outpatient, reader, date, variant)) {
                        occupied.add(new Existing(0, variant.plan().doctorId(), room.id(), start, end, 2));
                        opened++;
                        placed = true;
                        break outer;
                    }
                }
            }
            if (!placed) {
                log.debug("{} {} 未排上（诊室/值班冲突）", d.plan().deptName(), d.plan().doctorName());
            }
        }
        return opened;
    }

    /** 同一诊室时段重叠：一个诊室同一时段只能有一名出诊医师。 */
    private boolean roomBusy(List<Existing> occupied, long roomId, String start, String end) {
        return occupied.stream().anyMatch(o -> o.roomId() == roomId
                && start.compareTo(o.end()) < 0 && o.start().compareTo(end) < 0);
    }

    /** 某科室某天排班全量：200 返回行，无权限返回空（只用于互斥判断，不据此判「没班」）。 */
    private List<Existing> listDay(RoleSession reader, long deptId, LocalDate date) {
        RoleSession cand = reader != null && reader.token() != null && !reader.token().isBlank()
                ? reader : hospitalScheduler;
        if (cand == null || cand.token() == null || cand.token().isBlank()) {
            return List.of();
        }
        ObjectNode q = http.mapper().createObjectNode();
        q.put("deptId", deptId);
        q.put("startDate", date.toString());
        q.put("endDate", date.toString());
        CallResult r = http.post("/schedule/list", cand.token(), q.toString());
        if (r.bizCode() != 200) {
            return List.of();
        }
        List<Existing> out = new ArrayList<>();
        for (JsonNode n : r.data()) {
            out.add(new Existing(n.path("id").asLong(), n.path("doctorId").asLong(),
                    n.path("roomId").asLong(), n.path("startTime").asText("00:00"),
                    n.path("endTime").asText("23:59"), n.path("publishStatus").asInt(0)));
        }
        return out;
    }

    /** 读各科室诊室（HIS 主数据），用于多医生分诊室；读失败时退回 plan 上的首个诊室。 */
    public void loadRooms(RoleSession reader) {
        if (reader == null || reader.token() == null || reader.token().isBlank()) {
            return;
        }
        Map<Long, List<Room>> rooms = new LinkedHashMap<>();
        for (Plan p : plans()) {
            if (rooms.containsKey(p.deptId())) {
                continue;
            }
            ObjectNode body = http.mapper().createObjectNode();
            body.put("deptId", p.deptId());
            body.put("status", 1);
            CallResult r = http.post("/system/clinicRoom/list", reader.token(), body.toString());
            List<Room> list = new ArrayList<>();
            if (r.bizCode() == 200) {
                for (JsonNode n : r.data()) {
                    list.add(new Room(n.path("id").asLong(), n.path("name").asText("")));
                }
            }
            if (list.isEmpty() && p.roomId() > 0) {
                list.add(new Room(p.roomId(), p.roomName() == null ? "" : p.roomName()));
            }
            rooms.put(p.deptId(), list);
        }
        deptRooms = rooms;
        log.info("诊室主数据：{} 个科室", rooms.size());
    }

    /**
     * 某天的出诊计划：科室分组后按「科室ID + 星期」轮转选医生，再按位置分上午/下午/全天。
     *
     * <p>轮转而不是全排：一个科 20 位医生全上，排班页一天几百行不真实；固定取前 N 个，
     * 又会让同几位医生天天出诊、其余人永远没班。取模轮转两天不重样，且可复现。
     * 诊室按医生在当天的顺位错开：一轮之内一人一间，超出诊室数再按上午/下午错峰。
     */
    private Map<Long, List<Duty>> dutiesByDept(LocalDate date) {
        BizSimProperties.Journey cfg = props.getJourney();
        Map<Long, List<Plan>> byDept = new LinkedHashMap<>();
        for (Plan p : plans()) {
            byDept.computeIfAbsent(p.deptId(), k -> new ArrayList<>()).add(p);
        }
        int day = date.getDayOfWeek().getValue();
        int min = Math.max(1, cfg.getScheduleDoctorsPerDeptMin());
        int max = Math.max(min, cfg.getScheduleDoctorsPerDeptMax());
        Map<Long, List<Duty>> out = new LinkedHashMap<>();
        for (Map.Entry<Long, List<Plan>> e : byDept.entrySet()) {
            List<Plan> docs = e.getValue();
            int n = docs.size();
            if (n == 0) {
                continue;
            }
            List<Room> rooms = deptRooms.getOrDefault(e.getKey(), List.of());
            int lo = Math.min(n, min);
            int hi = Math.min(n, max);
            int count = lo + Math.floorMod((int) (e.getKey() % 7) + day, Math.max(1, hi - lo + 1));
            int offset = Math.floorMod((int) (e.getKey() / 7) + day, n);
            List<Duty> list = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                Plan p = docs.get((offset + i) % n);
                int shiftIdx = Math.floorMod(day + i, 3);
                long shift = switch (shiftIdx) {
                    case 0 -> SHIFT_AM;
                    case 1 -> SHIFT_PM;
                    default -> SHIFT_FULL;
                };
                String start = shift == SHIFT_PM ? "14:00" : "08:00";
                String end = shift == SHIFT_AM ? "12:00" : shift == SHIFT_PM ? "17:30" : "17:00";
                int source = shift == SHIFT_FULL ? p.totalSource() : Math.max(20, p.totalSource() / 2);
                Room room = rooms.isEmpty() ? new Room(p.roomId(), p.roomName())
                        : rooms.get(i % rooms.size());
                list.add(new Duty(p, shift, start, end, source, room.id(), room.name()));
            }
            out.put(e.getKey(), list);
        }
        return out;
    }

    private BizSimProperties.Journey.Clinic singleClinic(BizSimProperties.Journey cfg) {
        BizSimProperties.Journey.Clinic c = new BizSimProperties.Journey.Clinic();
        c.setDoctorId(cfg.getDoctorId());
        c.setDoctorName(cfg.getDoctorName());
        c.setRoomId(cfg.getRoomId());
        c.setRoomName(cfg.getRoomName());
        c.setTotalSource(cfg.getTotalSource());
        return c;
    }

    private boolean seedOne(RoleSession scheduler, RoleSession outpatient, RoleSession reader, LocalDate date, Duty duty) {
        Plan p = duty.plan();
        Found existing = findSchedule(reader, p.deptId(), date, p.doctorId());
        if (existing.id() > 0) {
            if (!existing.published()) {
                submitAndPublish(p.deptId(), scheduler, outpatient, existing.id());
            }
            return true;
        }
        BizSimProperties.Journey cfg = props.getJourney();
        ObjectNode body = http.mapper().createObjectNode();
        body.put("deptId", p.deptId());
        body.put("deptName", p.deptName());
        body.put("doctorId", p.doctorId());
        body.put("doctorName", p.doctorName());
        body.put("staffType", 1);
        body.put("scheduleDate", date.toString());
        // 开始/结束时间在 DTO 上是 @NotBlank，校验发生在 applyShift 之前，
        // 所以即使传了 shiftId 也必须显式带上一组时间，否则直接 400
        body.put("startTime", duty.startTime());
        body.put("endTime", duty.endTime());
        body.put("shiftId", duty.shiftId());
        body.put("totalSource", duty.totalSource());
        body.put("registFee", cfg.getRegistFee());
        body.put("diagnosisFee", cfg.getDiagnosisFee());
        body.put("diagnosisTier", 1);
        body.put("isExpert", 0);
        body.put("expertFee", "0.00");
        body.put("isAppointment", 1);
        body.put("appointmentSource", duty.totalSource());
        body.put("roomId", duty.roomId());
        body.put("roomName", duty.roomName());
        body.put("status", 1);

        CallResult created = postAsWriters(writers(p.deptId(), scheduler), "/schedule/scheduleUpsert", body.toString());
        if (created.bizCode() != 200) {
            log.warn("补排班失败 {}/{}：{} {}", p.deptName(), p.doctorName(), created.bizCode(), created.message());
            return false;
        }
        long id = findSchedule(reader, p.deptId(), date, p.doctorId()).id();
        if (id <= 0) {
            log.warn("补排班成功但没查到排班 ID：{}/{}", p.deptName(), p.doctorName());
            return false;
        }
        submitAndPublish(p.deptId(), scheduler, outpatient, id);
        log.info("已补排班：{} {}/{}（{}，{} 个号）", date, p.deptName(), p.doctorName(),
                duty.startTime() + "-" + duty.endTime(), duty.totalSource());
        return true;
    }

    private void submitAndPublish(long deptId, RoleSession scheduler, RoleSession outpatient, long scheduleId) {
        CallResult submit = postAsWriters(writers(deptId, scheduler), "/schedule/submit?scheduleId=" + scheduleId, "{}");
        if (submit.bizCode() != 200) {
            // 已经是待审核/已发布时提交会拒，这不是错误
            log.debug("提交排班 {}：{} {}", scheduleId, submit.bizCode(), submit.message());
        }
        RoleSession auditor = outpatient != null ? outpatient : scheduler;
        CallResult publish = http.post("/schedule/auditPublish?scheduleIds=" + scheduleId, auditor.token(), "{}");
        if (publish.bizCode() != 200) {
            log.warn("审核发布排班 {} 失败：{} {}", scheduleId, publish.bizCode(), publish.message());
        }
    }

    /**
     * 查当天同科室同医生的排班。
     *
     * <p>/schedule/list 的权限和写不是一套：前台导诊、门诊办都会 403「没有权限访问」，
     * 系统管理员能查全院，本科室排班员只查得动自己科。所以按「传入读取人 → 全院排班岗 →
     * 本科室排班员」依次试，别因为一个 403 就以为当天没班、把班重复开一遍。
     *
     * <p>返回值带发布状态：已发布（2）的班直接复用，不再重复走「提交→审核」，
     * 否则每次铺窗口都会对几百条已发布排班刷一遍失败日志。
     */
    private Found findSchedule(RoleSession reader, long deptId, LocalDate date, long doctorId) {
        List<RoleSession> candidates = new ArrayList<>(3);
        if (reader != null) {
            candidates.add(reader);
        }
        if (hospitalScheduler != null) {
            candidates.add(hospitalScheduler);
        }
        RoleSession own = deptScheduler == null ? null : deptScheduler.apply(deptId);
        if (own != null) {
            candidates.add(own);
        }
        for (RoleSession cand : candidates) {
            if (cand == null || cand.token() == null || cand.token().isBlank()) {
                continue;
            }
            Found found = findScheduleAs(cand, deptId, date, doctorId);
            if (found != null) {
                return found;
            }
        }
        log.warn("查当天排班失败（候选账号均无权限）：科室 {} 医生 {}", deptId, doctorId);
        return new Found(-1, 0);
    }

    /** 单次查询：200 时返回找到的排班（id=0 表示当天没有班）；非 200 返回 null。 */
    private Found findScheduleAs(RoleSession reader, long deptId, LocalDate date, long doctorId) {
        ObjectNode q = http.mapper().createObjectNode();
        q.put("deptId", deptId);
        q.put("startDate", date.toString());
        q.put("endDate", date.toString());
        if (doctorId > 0) {
            q.put("doctorId", doctorId);
        }
        CallResult r = http.post("/schedule/list", reader.token(), q.toString());
        if (r.bizCode() != 200) {
            log.debug("查排班 {} 失败：{} {}", reader.realName(), r.bizCode(), r.message());
            return null;
        }
        Found hit = new Found(0, 0);
        for (JsonNode n : r.data()) {
            long id = n.path("id").asLong();
            long doc = n.path("doctorId").asLong();
            if (doctorId > 0 ? doc == doctorId : doc == props.getJourney().getDoctorId()) {
                if (id > hit.id()) {
                    hit = new Found(id, n.path("publishStatus").asInt(0));
                }
            }
        }
        return hit;
    }

    /** 排班主键 + 发布状态（1-待审核 2-已发布）。 */
    private record Found(long id, int publishStatus) {
        boolean published() {
            return publishStatus == 2;
        }
    }
}
