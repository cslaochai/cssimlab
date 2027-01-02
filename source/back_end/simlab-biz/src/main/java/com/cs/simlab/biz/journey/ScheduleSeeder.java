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
    /** 写班之前的占用闸门：门诊的班撞上的往往不是别的门诊，是总值班和昨晚的夜班。 */
    private final RosterGate gate;

    /** HIS 库直读人员目录：出诊候选医师是「读」，一条 SQL 按岗位类别 + 科室取全。 */
    private final HisDbDirectory hisDb;
    /** 科室 → 写不进去的账号（HIS 判过越权）：学到一次就别每个医生都再撞一遍。 */
    private final Map<Long, java.util.Set<String>> badWriters = new java.util.concurrent.ConcurrentHashMap<>();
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
        this.hisDb = HisDbDirectory.from(props);
        this.gate = new RosterGate(http);
        // 规则表认不出的异常交给模型判（没配端点时为 null，行为跟以前一样）
        this.gate.setArbiter(RosterArbiter.of(props));
    }

    public void setRosterDepts(List<BizSimProperties.Journey.Dept> rosterDepts) {
        this.rosterDepts = rosterDepts;
    }

    public void setHospitalScheduler(RoleSession session) {
        this.hospitalScheduler = session;
    }

    /** 读单元规则表（连续夜班上限）用的账号：科室排班员没有 planRule:list，得单独给一个。 */
    public void setRuleReader(RoleSession session) {
        this.gate.setRuleReader(session);
    }

    /**
     * 写排班的候选人：先本科室排班员，再全院排班岗位，最后调用方给的兜底账号。
     *
     * <p>顺序反了就会像之前那样：全院那一个排班员给别的科建班，41 个科全被 HIS 判越权。
     * 已经被 HIS 判过越权的账号（{@link #badWriters}）不再进候选：那是配置漂移留下的死路，
     * 每写一条都重撞一次只会让日志里的「无权」把真正的冲突原因盖掉。
     */
    private List<RoleSession> writers(long deptId, RoleSession fallback) {
        List<RoleSession> out = new ArrayList<>(3);
        java.util.Set<String> tokens = new java.util.HashSet<>();
        java.util.Set<String> bad = badWriters.getOrDefault(deptId, java.util.Set.of());
        RoleSession dept = deptScheduler == null ? null : deptScheduler.apply(deptId);
        if (dept != null && dept.token() != null && !dept.token().isBlank() && tokens.add(dept.token())
                && !bad.contains(key(dept))) {
            out.add(dept);
        }
        RoleSession wide = hospitalScheduler;
        if (wide != null && wide.token() != null && !wide.token().isBlank() && tokens.add(wide.token())
                && !bad.contains(key(wide))) {
            out.add(wide);
        }
        if (fallback != null && fallback.token() != null && !fallback.token().isBlank() && tokens.add(fallback.token())
                && !bad.contains(key(fallback))) {
            out.add(fallback);
        }
        // 全被判过越权时仍然试一遍：配置可能已经修好，不能永久封死
        if (out.isEmpty()) {
            if (wide != null && wide.token() != null && !wide.token().isBlank()) {
                out.add(wide);
            } else if (dept != null) {
                out.add(dept);
            } else if (fallback != null) {
                out.add(fallback);
            }
        }
        return out;
    }

    private static String key(RoleSession s) {
        return s.realName() + "@" + s.roleCode() + "@" + s.deptId();
    }

    /**
     * 同一个写请求按候选人依次试 —— 但只在「换账号可能有用」时试。
     *
     * <p>HIS 的业务异常分两类：越权（换有全院数据范围的岗位能过）和规则冲突（时间重叠、
     * 岗后休息接不上，换谁来写都是同一条事实表、同一个结果）。过去不分类型一路换账号重试，
     * 一次「昨晚总值班夜班」的冲突被写成三条 500，最后一条还是越权，排查方向直接被带偏。
     */
    private CallResult postAsWriters(long deptId, List<RoleSession> writers, String path, String body) {
        CallResult last = null;
        for (RoleSession w : writers) {
            last = http.post(path, w.token(), body);
            if (last.bizCode() == 200) {
                return last;
            }
            RosterGate.Verdict verdict = gate.verdict(last.bizCode(), last.message(),
                    "门诊排班 /schedule/scheduleUpsert 写账号被拒，科室 " + deptId);
            if (!verdict.switchAccount()) {
                return last;
            }
            badWriters.computeIfAbsent(deptId, k -> java.util.concurrent.ConcurrentHashMap.newKeySet())
                    .add(key(w));
            log.debug("{} 写科室 {} 的排班被拒（{}），换下一个账号", w.realName(), deptId, last.message());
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

    /** 门诊医生岗位类别；/schedule/list 不传会把护理等纯出勤行一起返回。 */
    private static final int STAFF_TYPE_DOCTOR = 1;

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

    /**
     * 号源打满时按「加号」补能：加号走的就是 HIS 的加号接口，号段余量同步摊开并留痕。
     *
     * <p>加号不是第二套号源：HIS 按诊次卡上限（半天 20 / 全天 40），加号只能在余量里加。
     * 已经放到上限的班次直接跳过——补不进去是正常结果，不该每轮都刷一条失败日志；
     * 真要更多患者，走的是「多排医生 / 多开一个班次」，不是把一个人的号堆到 100 个。
     */
    public synchronized boolean topUpSource(RoleSession scheduler, RoleSession reader, LocalDate date) {
        int added = 0;
        int capped = 0;
        for (Plan p : plans()) {
            Found existing = findSchedule(reader, p.deptId(), date, p.doctorId());
            long id = existing.id();
            if (id <= 0) {
                continue;
            }
            int cap = sourceCapOf();
            int headroom = cap - Math.max(existing.totalSource(), 0);
            if (headroom <= 0) {
                capped++;
                continue;
            }
            // 一次别加满：按该医生一个班次的量补，仍受余量夹取
            int num = Math.min(headroom, Math.max(1, p.totalSource()));
            ObjectNode body = http.mapper().createObjectNode();
            body.put("scheduleId", id);
            body.put("addNum", num);
            body.put("reason", "仿真补号");
            CallResult r = postAsWriters(p.deptId(), writers(p.deptId(), scheduler), "/schedule/addSource", body.toString());
            if (r.bizCode() == 200) {
                added += num;
            } else {
                log.warn("加号失败 {}：{} {}", p.doctorName(), r.bizCode(), r.message());
            }
        }
        if (added > 0) {
            log.info("当日号源不足，按加号补入 {} 个号源（{} 个班次已在上限）", added, capped);
        } else if (capped > 0) {
            log.info("当日号源已全部放到班次上限（{} 个班次），需靠多排医生/多开班次扩容", capped);
        }
        return added > 0;
    }

    /**
     * 号满扩容：给本科室再开一个诊次。
     *
     * <p>一条排班 = 一个出诊诊次，HIS 卡死 20 号上限（OpdSourceQuota.PER_SHIFT_MAX），
     * 加号只能在余量里加。本科室当天所有班次都顶到上限时，真实门诊唯一的解法是
     * 「再开一个诊次」——同一位医生下午再出一班（上午/下午不重叠，HIS 允许同医生一天两条），
     * 而不是把一条班次的号堆到 40、100（历史欠账：曾有一条班被补号到 70 号）。
     *
     * <p>只在本科室里找：号源是科室的，把别的科室排满解决不了本科室挂不上号的问题。
     */
    public synchronized boolean topUpShift(RoleSession scheduler, RoleSession outpatient, RoleSession reader,
                                           LocalDate date, long deptId) {
        if (scheduler == null) {
            return false;
        }
        List<Existing> occupied = listDay(reader, deptId, date);
        BizSimProperties.Journey cfg = props.getJourney();
        // 只在标准门诊诊次里找：HIS 的排班时段与班别都由「班次字典」带出（缺 shiftId 直接 500
        // 「请选择班次」），午间/夜间门诊要开得先在班次字典里建一条，不是这里塞时间能绕过去的。
        Variant[] shifts = {new Variant(SHIFT_AM, "08:00", "12:00"), new Variant(SHIFT_PM, "14:00", "17:30")};
        for (Plan p : plans()) {
            if (p.deptId() != deptId || p.doctorId() <= 0) {
                continue;
            }
            for (Variant v : shifts) {
                // 该医生这个诊次已经有班：这是「号满」不是「没排」，重复开只会撞 HIS 的重叠校验
                boolean docBusy = occupied.stream().anyMatch(o -> o.doctorId() == p.doctorId()
                        && v.start().compareTo(o.end()) < 0 && o.start().compareTo(v.end()) < 0);
                if (docBusy) {
                    continue;
                }
                List<Room> rooms = deptRooms.getOrDefault(deptId,
                        p.roomId() > 0 ? List.of(new Room(p.roomId(), p.roomName())) : List.of());
                for (Room room : rooms) {
                    if (room.id() > 0 && roomBusy(occupied, room.id(), v.start(), v.end())) {
                        continue;
                    }
                    if (createShift(p, v, room, date, scheduler, outpatient, reader, deptId)) {
                        return true;
                    }
                }
                // 诊室全被占：HIS 只要求「启用状态的医生排班必须有诊室」（分诊台按诊室编号发号），
                // 并不卡「同一诊室同一时段只能一个医生」——今天本科室上午 5 条班次本来就只有 4 间诊室。
                // 真实门诊这时用机动诊室/共用诊室加号，这里退回本科室第一间诊室再试一次，
                // 否则号满了永远加不开，把「诊室排满」误报成「号满无解」。
                Room fallback = rooms.isEmpty()
                        ? (p.roomId() > 0 ? new Room(p.roomId(), p.roomName()) : null)
                        : rooms.get(0);
                if (fallback != null && fallback.id() > 0
                        && createShift(p, v, fallback, date, scheduler, outpatient, reader, deptId)) {
                    return true;
                }
            }
        }
        // 到这儿说明本科室配的医生上午/下午都已有班、或者诊室全被占：配置里这个科室的出诊医生太少，
        // 真实门诊的解法是科室再派一位医生出诊（往 journey.depts[].clinics 里加一位）。
        log.warn("号满扩容失败：科室 {} {} 无可用医生/诊室（配的医生都已排班或诊室占用），"
                + "加号已到诊次上限，且没有第二位医生可加开诊次", deptId, date);
        return false;
    }

    /**
     * 给一个出诊单元建一条班并提交发布（topUpShift 的实际开工动作）。
     *
     * @param room 诊室；{@code id<=0} 表示机动诊室，不挂诊室号（HIS 对医生出诊不强制挂诊室）
     * @return 建成并发布成功返回 true
     */
    private boolean createShift(Plan p, Variant v, Room room, LocalDate date, RoleSession scheduler,
                                RoleSession outpatient, RoleSession reader, long deptId) {
        BizSimProperties.Journey cfg = props.getJourney();
        ObjectNode body = http.mapper().createObjectNode();
        body.put("deptId", p.deptId());
        body.put("deptName", p.deptName());
        body.put("doctorId", p.doctorId());
        body.put("doctorName", p.doctorName());
        body.put("staffType", 1);
        body.put("scheduleDate", date.toString());
        body.put("startTime", v.start());
        body.put("endTime", v.end());
        if (v.shiftId() > 0) {
            // 午间/夜间门诊不属于字典里的标准班次（shiftId=0），只给起止时间，HIS 按时间段发号
            body.put("shiftId", v.shiftId());
        }
        body.put("totalSource", p.totalSource());
        body.put("registFee", cfg.getRegistFee());
        body.put("diagnosisFee", cfg.getDiagnosisFee());
        body.put("diagnosisTier", 1);
        body.put("isExpert", 0);
        body.put("expertFee", "0.00");
        body.put("isAppointment", 1);
        body.put("appointmentSource", p.totalSource());
        if (room.id() > 0) {
            body.put("roomId", room.id());
            body.put("roomName", room.name());
        }
        body.put("status", 1);
        CallResult created = postAsWriters(p.deptId(), writers(p.deptId(), scheduler),
                "/schedule/scheduleUpsert", body.toString());
        if (created.bizCode() != 200) {
            log.warn("加开诊次失败 {}/{} {}（诊室 {}）：{} {}", p.deptName(), p.doctorName(),
                    v.start() + "-" + v.end(), room.id() > 0 ? room.name() : "机动", created.bizCode(),
                    created.message());
            return false;
        }
        long id = 0;
        for (Existing e : listDay(reader, deptId, date)) {
            if (e.doctorId() == p.doctorId() && v.start().equals(e.start()) && e.id() > id) {
                id = e.id();
            }
        }
        if (id > 0) {
            submitAndPublish(p.deptId(), scheduler, outpatient, id);
        }
        log.info("号满扩容：{} {} 加开 {} 诊次（{} 个号，诊室 {}）", date, p.doctorName(),
                v.start() + "-" + v.end(), p.totalSource(), room.id() > 0 ? room.name() : "机动");
        return true;
    }

    /**
     * 一条排班的号源上限：恒定 20（与 HIS 侧 OpdSourceQuota.PER_SHIFT_MAX 同口径：一条排班 = 一个出诊诊次）。
     * 跟班次时长无关——全天班也是 20，一天要 40 就得排上午 + 下午两条。
     */
    private int sourceCapOf() {
        return 20;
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

    /**
     * 滚动补窗：窗口内「出诊医生数不足 minPerDept」的科室-日期按天补齐。
     *
     * <p>为什么不能只在启动时铺一次：窗口是「今天 + N 天」，只在启动铺一次的话，
     * 跑过几天窗口尾巴就空了（历史现象：未来第 7 天起门诊诊次全为 0，挂号页没有可约日期）。
     * 这里用一条只读 SQL 找缺口，只补缺的科室-日期；没有缺口时零写请求。
     */
    public synchronized int topUpWindow(RoleSession scheduler, RoleSession outpatient, RoleSession reader,
                                        LocalDate from, int days, int minPerDept, int maxDeptDays) {
        if (hisDb == null || !hisDb.available()) {
            return 0;
        }
        int days_ = Math.max(1, days);
        int min = Math.max(1, minPerDept);
        int budget = Math.max(1, maxDeptDays);
        Map<String, Integer> have = new java.util.HashMap<>();
        for (HisDbDirectory.ClinicDayStat s : hisDb.clinicDayStats(from, from.plusDays(days_ - 1))) {
            have.put(s.date() + "#" + s.deptId(), s.clinicDoctors());
        }
        int deptDays = 0;
        int filled = 0;
        for (int i = 0; i < days_ && deptDays < budget; i++) {
            LocalDate date = from.plusDays(i);
            for (Map.Entry<Long, List<Duty>> e : dutiesByDept(date).entrySet()) {
                if (deptDays >= budget) {
                    break;
                }
                if (have.getOrDefault(date + "#" + e.getKey(), 0) >= min) {
                    continue;
                }
                deptDays++;
                if (seedDeptDay(scheduler, outpatient, reader, date, e.getKey(), e.getValue()) > 0) {
                    filled++;
                }
            }
        }
        if (deptDays > 0) {
            log.info("门诊窗口补诊：处理 {} 个科室-日期，{} 个补出诊次", deptDays, filled);
        }
        return filled;
    }

    /** 只补指定科室的班：号源低水位是按科室判断的，不要每次都把全院重排一遍。 */    public synchronized void ensureTodaySchedule(RoleSession scheduler, RoleSession outpatient, RoleSession reader,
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
        // 这个人这一天在出勤事实里已经被谁占了：门诊读不到总值班，但总值班会拦门诊
        List<RoleSession> readers = gateReaders(reader, deptId, scheduler);
        // 门诊优先：病区坐班先把人整天占住，门诊永远排不进来（每科 0~1 人出诊、看板空白）。
        // 真实医院一个医生一天只有一条班——出门诊那天不排病区白班，所以先把覆盖门诊诊次的坐班撤掉。
        int released = releaseWardShifts(scheduler, date, deptId, duties, rows, occupied);
        RosterGate.Day busy = gate.day(readers, deptId, date);
        int opened = 0;
        int blocked = 0;
        int covered = 0;
        List<String> blockedWhy = new ArrayList<>();
        // 这一天已经有人用掉的医生：计划里的、补位的，都不许一天挂两个诊室
        java.util.Set<Long> used = new java.util.HashSet<>();
        for (Duty d : duties) {
            used.add(d.plan().doctorId());
        }
        for (Duty d : duties) {
            if (rows.stream().anyMatch(r -> r.doctorId() == d.plan().doctorId())) {
                opened++;
                continue;
            }
            boolean placed = false;
            boolean gaveUp = false;
            String why = null;
            // 首选班次被诊室占用时，按「班次 × 全部诊室」找空位；一个科 2~4 间诊室足够 2~4 名医生错开
            List<Room> rooms = deptRooms.getOrDefault(deptId, List.of(new Room(d.roomId(), d.roomName())));
            outer:
            for (Variant v : variantsOf(d)) {
                // 先过闸门再看诊室：时段本身就排不进去（总值班/夜班休息/别的门诊），
                // 换诊室、换班次、换写账号都是同一结果，一条请求都不该发
                if (busy != null) {
                    String blockedBy = busy.blockedBy(d.plan().doctorId(), v.shiftId());
                    if (blockedBy != null) {
                        why = why == null ? blockedBy : why;
                        continue;
                    }
                }
                for (Room room : rooms) {
                    if (roomBusy(occupied, room.id(), v.start(), v.end())) {
                        continue;
                    }
                    Duty variant = new Duty(d.plan(), v.shiftId(), v.start(), v.end(),
                            d.plan().totalSource(),
                            room.id(), room.name());
                    int outcome = seedOne(scheduler, outpatient, reader, date, variant, busy);
                    if (outcome == SEED_OK) {
                        occupied.add(new Existing(0, variant.plan().doctorId(), room.id(),
                                v.start(), v.end(), 2));
                        opened++;
                        placed = true;
                        break outer;
                    }
                    if (outcome == SEED_GIVE_UP) {
                        // 规则冲突：这个人的这一天已经定了，换班次/换诊室没有第二种写法能过
                        gaveUp = true;
                        why = "排班被 HIS 按规则拒（时间重叠/岗后休息）";
                        break outer;
                    }
                }
            }
            if (!placed && (gaveUp || why != null)) {
                blocked++;
                if (blockedWhy.size() < 3) {
                    blockedWhy.add(d.plan().doctorName() + "：" + why);
                }
                // 真实门诊遇到医生值班，排班员换个人出诊，不会让整个科室当天没号。
                // 补位只在「这个人今天确实排不进来」之后发生，且一名替补只接一个诊室。
                if (substitute(scheduler, outpatient, reader, date, deptId, name(duties, deptId), d,
                        busy, occupied, rooms, used)) {
                    opened++;
                    covered++;
                }
            }
        }
        // 让位不是失败：冲突是 HIS 判的、也是真的，这里只留一句能看懂的汇总，不再逐条刷 WARN
        if (blocked > 0) {
            log.info("{} {} 铺班：开诊 {} 个（其中补位 {} 个），{} 个出诊单元因在岗/休息冲突让位（{}）",
                    name(duties, deptId), date, opened, covered, blocked, String.join("；", blockedWhy));
        }
        return opened;
    }

    private static String name(List<Duty> duties, long deptId) {
        return duties.isEmpty() || duties.get(0).plan().deptName() == null
                ? String.valueOf(deptId) : duties.get(0).plan().deptName();
    }

    /** 一个科室一天最多让位几条病区坐班：等于出诊单元数，别一次把整科白班撤空。 */
    private static final int MAX_RELEASE_PER_DEPT_DAY = 3;

    /**
     * 病区坐班让位门诊：撤掉「整段坐班白班」，把这些行从当天已有排班里剔除。
     *
     * <p>为什么要撤：一个医生一天在 HIS 只能有一条覆盖全天的班。库里有一批历史坐班数据
     * （全院 08:00-17:30 / 08:00-18:00，每人一条，覆盖 70 个科室 1894 人），同一人再排门诊就被判
     * 「时段重叠」，整科零出诊、看板空白。真实排班员是「排的时候就不重叠」：这人今天出门诊，
     * 病区白班改派别人。这批冲突行只能先清掉，否则门诊一条也排不进来。
     *
     * <p>只管两种坐班白班（08:00-17:30、08:00-18:00）。轮班制的时段（急诊 08:00-16:00、
     * 11:00-19:00、16:00-23:00、16:00-00:00、18:00-08:00、00:00-08:00、24 小时班）一律不动——
     * 那是值守，不是坐班，不能为了让谁上午出个门诊就把人家全天班撤了。
     * 急诊序列科室（{@code dept_type} 含急诊）整科不让位：急诊白班是值守，缺人就是缺人，
     * 门诊少一位医生也不能从这里抽人。
     */
    private int releaseWardShifts(RoleSession scheduler, LocalDate date, long deptId, List<Duty> duties,
                                  List<Existing> rows, List<Existing> occupied) {
        if (hisDb == null || !hisDb.available() || duties.isEmpty()) {
            return 0;
        }
        if (hisDb.erDeptIds().contains(deptId)) {
            return 0;
        }
        List<HisDbDirectory.DoctorShift> all = hisDb.doctorShifts(date, deptId);
        if (all.isEmpty()) {
            return 0;
        }
        int released = 0;
        for (Duty d : duties) {
            if (released >= MAX_RELEASE_PER_DEPT_DAY) {
                break;
            }
            for (HisDbDirectory.DoctorShift s : all) {
                if (s.empId() != d.plan().doctorId() || s.clinicFlag() != 0 || s.dutyStatus() != 1
                        || (s.publishStatus() != 1 && s.publishStatus() != 2 && s.publishStatus() != 4)) {
                    continue;
                }
                if (!wardDeskShift(s.startTime(), s.endTime())) {
                    continue;
                }
                if (deleteAsWriters(deptId, writers(deptId, scheduler), s.id())) {
                    released++;
                    long id = s.id();
                    rows.removeIf(r -> r.id() == id);
                    occupied.removeIf(r -> r.id() == id);
                    log.info("{} {} {}/{} 出门诊，撤掉当天坐班白班（{}~{}）",
                            date, d.plan().deptName(), d.plan().doctorName(), s.empName(),
                            s.startTime(), s.endTime());
                    break;
                }
            }
        }
        return released;
    }

    /** 是不是「坐班白班」：08:00 起、17:30 或 18:00 止。轮班制时段不在此列。 */
    private static boolean wardDeskShift(String start, String end) {
        if (start == null || end == null) {
            return false;
        }
        return "08:00".equals(start.trim()) && ("17:30".equals(end.trim()) || "18:00".equals(end.trim()));
    }

    /** 撤班：DELETE 走真实接口，按候选账号依次试（权限口径与写班一致）。 */
    private boolean deleteAsWriters(long deptId, List<RoleSession> writers, long scheduleId) {
        for (RoleSession w : writers) {
            CallResult r = http.delete("/schedule/deleteById?id=" + scheduleId, w.token());
            if (r.bizCode() == 200) {
                return true;
            }
            log.debug("撤班 {} 被拒（{}）：{} {}", scheduleId, w.realName(), r.bizCode(), r.message());
        }
        return false;
    }

    /**
     * 补位：原计划医生当天被人占着（总值班/夜班后休息/门诊已排），换本科室另一名空闲医生出诊。
     *
     * <p>不补位的话，一个科的两名计划医生碰巧都值总值班，这天整科开诊 0 个 —— 挂号页上
     * 该科当天一条号都没有，看着像造数漏了科室，其实是没人愿意换班。
     */
    private boolean substitute(RoleSession scheduler, RoleSession outpatient, RoleSession reader,
                               LocalDate date, long deptId, String deptName, Duty d, RosterGate.Day busy,
                               List<Existing> occupied, List<Room> rooms, java.util.Set<Long> used) {
        List<Doc> pool = doctorPool(reader, deptId);
        if (pool.isEmpty()) {
            return false;
        }
        int tries = 0;
        for (Doc doc : pool) {
            if (tries >= 2) {
                break;
            }
            if (doc.id() <= 0 || used.contains(doc.id())) {
                continue;
            }
            tries++;
            for (Variant v : variantsOf(d)) {
                if (busy != null && !busy.fits(doc.id(), v.shiftId())) {
                    continue;
                }
                for (Room room : rooms) {
                    if (roomBusy(occupied, room.id(), v.start(), v.end())) {
                        continue;
                    }
                    Plan p = new Plan(deptId, deptName, doc.id(), doc.name(),
                            room.id(), room.name(), d.plan().totalSource());
                    Duty variant = new Duty(p, v.shiftId(), v.start(), v.end(),
                            p.totalSource(),
                            room.id(), room.name());
                    if (seedOne(scheduler, outpatient, reader, date, variant, busy) == SEED_OK) {
                        used.add(doc.id());
                        occupied.add(new Existing(0, doc.id(), room.id(), v.start(), v.end(), 2));
                        log.debug("补位 {} {}：{} 顶 {} 出诊", deptName, date, doc.name(), d.plan().doctorName());
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** 科室在职医生（替补池）：按科室查一次缓存一小时，别每次补位都翻员工档案。 */
    private record Doc(long id, String name) {
    }

    private record Pool(long at, List<Doc> docs) {
    }

    private final Map<Long, Pool> doctorPools = new java.util.concurrent.ConcurrentHashMap<>();

    private List<Doc> doctorPool(RoleSession reader, long deptId) {
        Pool hit = doctorPools.get(deptId);
        if (hit != null && System.currentTimeMillis() - hit.at() < 3600_000L) {
            return hit.docs();
        }
        // 读走库：一条 SQL 按岗位类别（1医生）+ 科室取全。接口那条 pageSize=50 是硬上限，
        // 科室医生超过 50 人就会漏排，且每个科室都要单独问一次。
        if (hisDb != null && hisDb.available()) {
            List<HisDbDirectory.Person> rows = hisDb.peopleOfStaffType(1, deptId);
            if (!rows.isEmpty()) {
                List<Doc> docs = new ArrayList<>();
                java.util.Set<Long> seen = new java.util.LinkedHashSet<>();
                for (HisDbDirectory.Person p : rows) {
                    if (p.empId() > 0 && !p.empName().isBlank() && seen.add(p.empId())) {
                        docs.add(new Doc(p.empId(), p.empName()));
                    }
                }
                doctorPools.put(deptId, new Pool(System.currentTimeMillis(), docs));
                return docs;
            }
        }
        RoleSession cand = reader != null && reader.token() != null && !reader.token().isBlank()
                ? reader : hospitalScheduler;
        if (cand == null || cand.token() == null || cand.token().isBlank()) {
            return List.of();
        }
        String url = "/system/employee/listPage?pageNum=1&pageSize=50&status=1&employmentStatus=1"
                + "&staffType=1&deptId=" + deptId;
        CallResult r = http.get(url, cand.token());
        if (r.bizCode() != 200) {
            return List.of();
        }
        List<Doc> docs = new ArrayList<>();
        for (JsonNode n : r.data().path("records")) {
            long id = n.path("id").asLong();
            String empName = n.path("empName").asText("");
            if (id > 0 && !empName.isBlank()) {
                docs.add(new Doc(id, empName));
            }
        }
        doctorPools.put(deptId, new Pool(System.currentTimeMillis(), docs));
        return docs;
    }

    /** 一个出诊单元的候选班次（上午/下午两个诊次），去重后按顺序试。全天班不再作为候选：
     * 号源口径是「一条排班 = 一个诊次 = 20」，全天 40 必须落成上午 + 下午两条行。 */
    private record Variant(long shiftId, String start, String end) {
    }

    private List<Variant> variantsOf(Duty d) {
        List<Variant> out = new ArrayList<>(4);
        java.util.Set<Long> seen = new java.util.LinkedHashSet<>();
        // 计划里的全天班（或取不到班次）一律折成上午，进而由下面补上下午
        long primary = d.shiftId() == SHIFT_FULL || d.shiftId() <= 0 ? SHIFT_AM : d.shiftId();
        for (long shiftId : new long[]{primary, SHIFT_AM, SHIFT_PM}) {
            if (shiftId == SHIFT_FULL || !seen.add(shiftId)) {
                continue;
            }
            String start = shiftId == SHIFT_PM ? "14:00" : "08:00";
            String end = shiftId == SHIFT_PM ? "17:30" : "12:00";
            out.add(new Variant(shiftId, start, end));
        }
        return out;
    }

    /** 读占用/读班次字典的人选：先调用方给的读取账号，再全院排班岗，最后本科室排班员。 */
    private List<RoleSession> gateReaders(RoleSession reader, long deptId, RoleSession scheduler) {
        List<RoleSession> readers = new ArrayList<>(4);
        if (reader != null) {
            readers.add(reader);
        }
        if (hospitalScheduler != null) {
            readers.add(hospitalScheduler);
        }
        RoleSession own = deptScheduler == null ? null : deptScheduler.apply(deptId);
        if (own != null) {
            readers.add(own);
        }
        if (scheduler != null) {
            readers.add(scheduler);
        }
        gate.setShiftReaders(readers);
        gate.warmUp();
        return readers;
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
        q.put("staffType", STAFF_TYPE_DOCTOR);
        q.put("startDate", date.toString());
        q.put("endDate", date.toString());
        CallResult r = http.post("/schedule/list", cand.token(), q.toString());
        if (r.bizCode() != 200) {
            return List.of();
        }
        List<Existing> out = new ArrayList<>();
        for (JsonNode n : r.data()) {
            long id = n.path("id").asLong();
            // 纯出勤/休息行只有 staffScheduleId，没有门诊号源主键，不能走门诊提交审核。
            if (id <= 0) {
                continue;
            }
            out.add(new Existing(id, n.path("doctorId").asLong(),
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
                // 只排上午/下午两个诊次，不再排「全天门诊」一条：真实门诊按诊次出号，
                // 一条全天班放 40 号在挂号看板上就是一个医生一天 40 个号全挤在同一条行里，
                // 上午/下午的余量分不开，加号也没法按时段控制。
                long shift = Math.floorMod(day + i, 2) == 0 ? SHIFT_AM : SHIFT_PM;
                String start = shift == SHIFT_PM ? "14:00" : "08:00";
                String end = shift == SHIFT_PM ? "17:30" : "12:00";
                // 配置里的 total-source 是**一条排班（一个诊次）**的号源数（20，15 分钟一个患者）。
                // 一个医生一天最多两条（上午 + 下午）= 40，不许再乘倍。
                int source = p.totalSource();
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

    /** 铺班结果：成 / 可换班次再试 / 这个人这一天到此为止。 */
    private static final int SEED_OK = 1;
    private static final int SEED_RETRY = 0;
    private static final int SEED_GIVE_UP = -1;

    private int seedOne(RoleSession scheduler, RoleSession outpatient, RoleSession reader, LocalDate date,
                        Duty duty, RosterGate.Day busy) {
        Plan p = duty.plan();
        Found existing = findSchedule(reader, p.deptId(), date, p.doctorId());
        if (existing.id() > 0) {
            if (!existing.published()) {
                submitAndPublish(p.deptId(), scheduler, outpatient, existing.id());
            }
            return SEED_OK;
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

        CallResult created = postAsWriters(p.deptId(), writers(p.deptId(), scheduler),
                "/schedule/scheduleUpsert", body.toString());
        if (created.bizCode() != 200) {
            RosterGate.Verdict verdict = gate.verdict(created.bizCode(), created.message(),
                    "门诊补排班 " + date + " 科室 " + p.deptName() + " 医生 " + p.doctorName()
                            + " 班次 " + duty.startTime() + "~" + duty.endTime());
            if (verdict.giveUpPerson()) {
                // 规则冲突（时间重叠/岗后休息）：HIS 的结论是确定的，换班次也只是换个时段再撞一次
                log.debug("补排班让位 {}/{} {}：{}", p.deptName(), p.doctorName(), date, created.message());
                return SEED_GIVE_UP;
            }
            log.warn("补排班失败 {}/{}：{} {}（{}）", p.deptName(), p.doctorName(), created.bizCode(),
                    created.message(), verdict.advice());
            return SEED_RETRY;
        }
        long id = findSchedule(reader, p.deptId(), date, p.doctorId()).id();
        if (id <= 0) {
            log.warn("补排班成功但没查到排班 ID：{}/{}", p.deptName(), p.doctorName());
            return SEED_RETRY;
        }
        if (busy != null) {
            busy.markBusy(p.doctorId(), duty.shiftId());
        }
        submitAndPublish(p.deptId(), scheduler, outpatient, id);
        log.info("已补排班：{} {}/{}（{}，{} 个号）", date, p.deptName(), p.doctorName(),
                duty.startTime() + "-" + duty.endTime(), duty.totalSource());
        return SEED_OK;
    }

    private void submitAndPublish(long deptId, RoleSession scheduler, RoleSession outpatient, long scheduleId) {
        if (scheduleId <= 0) {
            return;
        }
        CallResult submit = postAsWriters(deptId, writers(deptId, scheduler), "/schedule/submit?scheduleId=" + scheduleId, "{}");
        if (submit.bizCode() != 200) {
            // 已经是待审核/已发布时提交会拒，这不是错误
            log.debug("提交排班 {}：{} {}", scheduleId, submit.bizCode(), submit.message());
        }
        RoleSession auditor = outpatient != null ? outpatient : scheduler;
        CallResult publish = http.post("/schedule/auditPublish?scheduleIds=" + scheduleId, auditor.token(), "{}");
        if (publish.bizCode() != 200) {
            // 这条已经不是待审核（被别的轮次先发布了，或还在草稿）：幂等命中，不是失败
            if (gate.verdict(publish.bizCode(), publish.message(), "门诊排班审核发布 " + scheduleId)
                    .kind() == RosterGate.Kind.DUPLICATE) {
                log.debug("审核发布排班 {}：{}", scheduleId, publish.message());
                return;
            }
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
        return new Found(-1, 0, 0, "", "");
    }

    /** 单次查询：200 时返回找到的排班（id=0 表示当天没有班）；非 200 返回 null。 */
    private Found findScheduleAs(RoleSession reader, long deptId, LocalDate date, long doctorId) {
        ObjectNode q = http.mapper().createObjectNode();
        q.put("deptId", deptId);
        q.put("staffType", STAFF_TYPE_DOCTOR);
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
        Found hit = new Found(0, 0, 0, "", "");
        for (JsonNode n : r.data()) {
            long id = n.path("id").asLong();
            long doc = n.path("doctorId").asLong();
            if (id <= 0) {
                continue;
            }
            if (doctorId > 0 ? doc == doctorId : doc == props.getJourney().getDoctorId()) {
                if (id > hit.id()) {
                    hit = new Found(id, n.path("publishStatus").asInt(0), n.path("totalSource").asInt(0),
                            n.path("startTime").asText(""), n.path("endTime").asText(""));
                }
            }
        }
        return hit;
    }

    /** 排班主键 + 发布状态（1-待审核 2-已发布）+ 已放号源与班次窗口，补号时要靠它们判还能不能再加。 */
    private record Found(long id, int publishStatus, int totalSource, String startTime, String endTime) {
        boolean published() {
            return publishStatus == 2;
        }
    }
}
