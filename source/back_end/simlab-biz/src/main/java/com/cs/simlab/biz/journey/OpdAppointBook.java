package com.cs.simlab.biz.journey;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.biz.persona.DeptHeat;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 门诊预约簿：给未来几天的出诊单元提前约号（regist_source=4-预约）。
 *
 * <p>为什么单独做一层：门诊号在真实三甲里七成是提前约走的，窗口只补剩下的三成。
 * 仿真如果只在当天现场挂号，HIS 的预约看板永远是 0 条，排班也一样是「开了但没人约」——
 * 用户看到的「预约这么少」就是这么来的。当天挂号按渠道摊只能改渠道构成，
 * 改不了「未来日的号有没有被约住」这件事，所以要在排班窗口里往前铺。
 *
 * <p>怎么约：先看哪几天已经开了班（HIS 排班窗口由 {@link ScheduleSeeder} 铺），
 * 再按「科室 × 排班」逐个号段约，每个出诊单元约 {@code appointPerUnit} 个；
 * 预约池扣的是 appointment_source，和现场号源互不吃（HIS 的 SQL 两个池都扣总余量，
 * 池满会直接返回「已约满」，本层只在返回成功时才记数）。
 */
public final class OpdAppointBook {

    private static final Logger log = LoggerFactory.getLogger(OpdAppointBook.class);

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    private final BizSimProperties props;
    private final JsonHttp http;
    private final PatientPool pool;
    private final Random random;

    /** 每个「日期|排班」已经约出去几个：一天内多次补约不会把同一个班次约爆。 */
    private final Map<String, AtomicInteger> booked = new ConcurrentHashMap<>();

    public OpdAppointBook(BizSimProperties props, JsonHttp http, PatientPool pool, Random random) {
        this.props = props;
        this.http = http;
        this.pool = pool;
        this.random = random;
    }

    /**
     * 给未来 1..daysAhead 天铺一轮预约。
     *
     * @param registrar 有挂号权限的岗位（窗口收费员 10015 就够，预约与现场同一个建单接口）
     * @param reader    能看全院排班的读取岗位（管理员）；为空时退回 registrar
     * @param depts     出诊科室矩阵（花名册），按科室查排班
     * @return 看板用的统计：哪天约了多少、哪些班次约满了
     */
    public Map<String, Object> seed(RoleSession registrar, RoleSession reader,
                                    List<BizSimProperties.Journey.Dept> depts, int daysAhead) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (registrar == null) {
            out.put("error", "没有挂号岗位，跳过预约簿");
            return out;
        }
        RoleSession read = reader != null ? reader : registrar;
        int days = Math.max(1, Math.min(7, daysAhead));
        int perUnit = Math.max(1, props.getJourney().getAppointPerUnit());
        int perDayLimit = Math.max(1, props.getJourney().getMaxVisitsPerPatientPerDay());
        preloadExisting(read, days);
        Map<String, Integer> byDay = new LinkedHashMap<>();
        AtomicInteger units = new AtomicInteger();
        AtomicInteger unitsTouched = new AtomicInteger();
        AtomicInteger ok = new AtomicInteger();
        AtomicInteger skipped = new AtomicInteger();
        AtomicInteger failed = new AtomicInteger();
        long startedAt = System.currentTimeMillis();

        List<BizSimProperties.Journey.Dept> list = depts == null ? List.of() : new ArrayList<>(depts);
        for (int d = 1; d <= days; d++) {
            LocalDate day = LocalDate.now().plusDays(d);
            int dayCount = 0;
            // 科室顺序每天轮一遍：跑一半被打断时，预约也是摊在全院，不会全都压在前面几个科
            java.util.Collections.rotate(list, d * 7 % Math.max(1, list.size()));
            for (BizSimProperties.Journey.Dept dept : list) {
                if (dept == null || dept.getId() == null || dept.getId() <= 0) {
                    continue;
                }
                // 预约号量按科室热度打折：热门科满额，普通科七成，低频科四成
                int unitQuota = Math.max(1, (int) Math.round(perUnit * DeptHeat.of(dept.getName()).bookFactor()));
                for (JsonNode row : schedules(read, dept.getId(), day)) {
                    long scheduleId = row.path("id").asLong(0);
                    if (scheduleId <= 0 || row.path("availableSource").asInt(0) <= 0) {
                        continue;
                    }
                    units.incrementAndGet();
                    int want = Math.min(unitQuota, row.path("availableSource").asInt(0));
                    int done = bookSchedule(registrar, scheduleId, row, day, want, perDayLimit, skipped, failed);
                    if (done > 0) {
                        unitsTouched.incrementAndGet();
                    }
                    dayCount += done;
                    ok.addAndGet(done);
                    // 与 HIS 同机：一次预约一行写，间隔 120ms，一天铺完不会把 HIS 的连接池占满
                    sleep(120);
                }
            }
            byDay.put(day.format(DAY), dayCount);
            log.info("门诊预约簿 {}：约出 {} 个（未来第 {} 天）", day, dayCount, d);
        }
        out.put("days", days);
        out.put("units", units.get());
        out.put("unitsTouched", unitsTouched.get());
        out.put("booked", ok.get());
        out.put("skipped", skipped.get());
        out.put("failed", failed.get());
        out.put("byDay", byDay);
        out.put("elapsedMs", System.currentTimeMillis() - startedAt);
        log.info("门诊预约簿就绪：{} 天 / {} 个出诊单元，约出 {} 个、跳过 {} 个、失败 {} 个，耗时 {}ms",
                days, units.get(), ok.get(), skipped.get(), failed.get(), out.get("elapsedMs"));
        return out;
    }

    /** 当前预约簿的占用情况（观察台用）：日期 → 已约数。 */
    public Map<String, Integer> snapshot() {
        Map<String, Integer> byDay = new LinkedHashMap<>();
        booked.forEach((k, v) -> byDay.merge(k.substring(0, k.indexOf('|')), v.get(), Integer::sum));
        return byDay;
    }

    /**
     * 预热未来区间已有的在途号：重启/重铺前按 HIS 存量号回填患者当日已用次数，
     * 防止内存计数丢失后同一患者在同一天被反复再约。急诊号不占此口径，不纳入计数。
     */
    private void preloadExisting(RoleSession reader, int days) {
        LocalDate start = LocalDate.now().plusDays(1);
        LocalDate end = LocalDate.now().plusDays(days);
        ObjectNode q = http.mapper().createObjectNode();
        q.put("startDate", start.format(DAY));
        q.put("endDate", end.format(DAY));
        CallResult r = http.post("/appoint/boardList", reader.token(), q.toString());
        if (r.bizCode() != 200 || r.data() == null || !r.data().isArray()) {
            return;
        }
        Map<String, AtomicInteger> existing = new ConcurrentHashMap<>();
        for (JsonNode n : r.data()) {
            int status = n.path("registStatus").asInt(0);
            if (status != 1 && status != 2 && status != 3) {
                continue;
            }
            int type = n.path("registType").asInt(0);
            if (type == 3) {
                continue;
            }
            long pid = n.path("patientId").asLong(0);
            String visit = n.path("visitDate").asText("");
            if (pid <= 0 || visit.isBlank()) {
                continue;
            }
            existing.computeIfAbsent(pid + "|" + visit, k -> new AtomicInteger()).incrementAndGet();
        }
        existing.forEach((k, v) -> {
            int sep = k.indexOf('|');
            long pid = Long.parseLong(k.substring(0, sep));
            LocalDate date = LocalDate.parse(k.substring(sep + 1));
            pool.preloadUsage(pid, date, v.get());
        });
    }

    /** 一个排班能约几个：号段还有余号才约，号段余量与排班余量都算。 */
    private int bookSchedule(RoleSession registrar, long scheduleId, JsonNode row, LocalDate day,
                             int want, int perDayLimit, AtomicInteger skipped, AtomicInteger failed) {
        List<JsonNode> segs = slots(registrar, scheduleId);
        if (segs.isEmpty()) {
            return 0;
        }
        String key = day.format(DAY) + "|" + scheduleId;
        AtomicInteger counter = booked.computeIfAbsent(key, k -> new AtomicInteger());
        int done = 0;
        int cursor = 0;
        int dupes = 0;
        for (int i = 0; i < want; i++) {
            if (counter.get() >= capOf(segs)) {
                break;
            }
            // 从前往后摊号段：真实的预约也是先约早时段，约满了再往下午去
            JsonNode seg = null;
            while (cursor < segs.size()) {
                JsonNode s = segs.get(cursor);
                if (segBooked(s) .get() < s.path("totalSource").asInt(0)
                        && s.path("availableSource").asInt(0) > 0) {
                    seg = s;
                    break;
                }
                cursor++;
            }
            if (seg == null) {
                break;
            }
            ReusedPatient patient = pool.size() == 0 ? null : pool.next(random, day, perDayLimit);
            if (patient == null || patient.patientId() <= 0) {
                skipped.incrementAndGet();
                break;
            }
            ObjectNode a = http.mapper().createObjectNode();
            a.put("patientId", patient.patientId());
            a.put("scheduleId", scheduleId);
            long slotId = seg.path("id").asLong(0);
            if (slotId > 0) {
                a.put("slotId", slotId);
            }
            String slotTime = seg.path("startTime").asText("");
            if (!slotTime.isBlank()) {
                a.put("slotTime", slotTime);
            }
            // 预约簿上的号都是初诊号（复诊要挂原病历，属于就诊中发生的事，不该提前几天约）
            a.put("visitType", 1);
            a.put("registSource", 4);
            CallResult r = http.post("/appoint/appointUpsert", registrar.token(), a.toString());
            if (r.bizCode() == 200) {
                done++;
                counter.incrementAndGet();
                segBooked(seg).incrementAndGet();
                continue;
            }
            String msg = r.message() == null ? "" : r.message();
            if (msg.contains("不可重复")) {
                // 同一位患者已经约过这个排班：换个人再来，连续撞同一个说明池子太小，收手
                skipped.incrementAndGet();
                if (++dupes >= 6) {
                    break;
                }
                i--;
                continue;
            }
            if (msg.contains("约满")) {
                segBooked(seg).set(seg.path("totalSource").asInt(1));
                break;
            }
            failed.incrementAndGet();
            if (failed.get() <= 3) {
                log.warn("预约簿建单失败（排班 {}）：{} {}", scheduleId, r.bizCode(), msg);
            }
            break;
        }
        return done;
    }

    /** 号段的已占位（本地计数）：只防自己把同一段约爆，HIS 侧仍是它自己的事务扣减。 */
    private final Map<Long, AtomicInteger> segUsed = new ConcurrentHashMap<>();

    private AtomicInteger segBooked(JsonNode seg) {
        long id = seg.path("id").asLong(0);
        // used_source 已经把预约与现场都算进去了（HIS 两个池都从总余量扣），这里以它为准
        int used = Math.max(seg.path("usedSource").asInt(0), seg.path("usedAppointmentSource").asInt(0));
        return segUsed.computeIfAbsent(id, k -> new AtomicInteger(used));
    }

    private int capOf(List<JsonNode> segs) {
        int cap = 0;
        for (JsonNode s : segs) {
            cap += Math.max(1, s.path("totalSource").asInt(1));
        }
        return cap;
    }

    private List<JsonNode> schedules(RoleSession reader, long deptId, LocalDate day) {
        ObjectNode q = http.mapper().createObjectNode();
        q.put("deptId", deptId);
        q.put("visitDate", day.format(DAY));
        CallResult r = http.post("/schedule/selectList", reader.token(), q.toString());
        List<JsonNode> out = new ArrayList<>();
        if (r.bizCode() != 200 || r.data() == null || !r.data().isArray()) {
            return out;
        }
        for (JsonNode n : r.data()) {
            out.add(n);
        }
        return out;
    }

    private List<JsonNode> slots(RoleSession s, long scheduleId) {
        CallResult r = http.get("/schedule/slotList?scheduleId=" + scheduleId, s.token());
        List<JsonNode> out = new ArrayList<>();
        if (r.bizCode() != 200 || r.data() == null || !r.data().isArray()) {
            return out;
        }
        for (JsonNode n : r.data()) {
            out.add(n);
        }
        return out;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
