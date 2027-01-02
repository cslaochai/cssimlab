package com.cs.simlab.biz.journey;

import com.cs.simlab.biz.persona.DeptHeat;
import com.cs.simlab.biz.persona.DeptProfile;
import com.cs.simlab.common.util.SimRand;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 门诊当班看板：把「今天已经发布的所有出诊单元」摊成可挂号的格子，按配额把患者铺到每个医生身上。
 *
 * <p>为什么要有这一层：原来的取号是「从当天号源池里随机挑一个离现在两小时内的号段」。
 * 结果是 ——
 * <ul>
 *   <li>下午班的医生上午一个号都挂不到（号段离现在 4 小时，被两小时窗口筛掉了），
 *       看板上就是「这个人今天有班、但一个人都没有」；</li>
 *   <li>高峰时段的几个科室被反复挑中，老年病科、产科、烧伤整形这些一天挂零；</li>
 *   <li>号源是按「点」而不是按「班次」消费的，一天跑完，号源用了 12%，人却都挤在急诊。</li>
 * </ul>
 *
 * <p>真实门诊是「先看今天谁出诊，再按班次把患者分下去」：每个出诊单元（医生 × 班次）
 * 都有当天的目标号量，谁缺口大先给谁；正在开诊的班次优先，其次是马上要开诊的，
 * 最后才是已经收班的（下午补录上午的迟到患者，挂的是预约取号，真实门诊也这么接）。
 * 号源总量、单班次上限仍然以 HIS 为准：看板只在 HIS 的余量里分配，超了照样由 HIS 判约满。
 */
public final class OpdDayBoard {

    private static final Logger log = LoggerFactory.getLogger(OpdDayBoard.class);

    /** HIS 一个诊次（一条排班）的号源上限：与 OpdSourceQuota.PER_SHIFT_MAX 同口径。 */
    private static final int SHIFT_SOURCE_MAX = 20;

    /** 一个号段（半小时一档）；slotId=0 表示号段还没生成，挂号只带排班号。 */
    public record Segment(long slotId, String startTime, int totalSource, int usedSource) {
    }

    /**
     * 一条已发布的出诊单元（排班）：科室 × 医生 × 班次 + 当天号源与已用。
     *
     * <p>totalSource / usedSource 由 {@link MasterDataService} 从 /schedule/selectList + /schedule/slotList
     * 的真实回包里摊出来，不按配置猜——HIS 加过号的班次，上限就不是 20 了。
     */
    public record Unit(long scheduleId, long deptId, String deptName, long doctorId, String doctorName,
                       String startTime, String endTime, int totalSource, int usedSource,
                       List<Segment> segments, String roomName) {

        /** 老调用点（没有诊室字段的场景）：诊室留空。 */
        public Unit(long scheduleId, long deptId, String deptName, long doctorId, String doctorName,
                    String startTime, String endTime, int totalSource, int usedSource,
                    List<Segment> segments) {
            this(scheduleId, deptId, deptName, doctorId, doctorName, startTime, endTime,
                    totalSource, usedSource, segments, "");
        }
    }

    /** 号段级格子：真正扣号的地方。 */
    private static final class Seat {
        final long slotId;
        final String slotTime;
        final int timeMin;
        final int cap;
        final AtomicInteger booked;
        volatile boolean full;

        Seat(long slotId, String slotTime, int timeMin, int cap, int used) {
            this.slotId = slotId;
            this.slotTime = slotTime == null ? "" : slotTime;
            this.timeMin = timeMin;
            this.cap = Math.max(1, cap);
            this.booked = new AtomicInteger(Math.max(0, Math.min(used, this.cap)));
        }
    }

    /** 班次级格子：配额（当天这个医生该看多少人）挂在它上面。 */
    private static final class Cell {
        final Unit unit;
        final int startMin;
        final int endMin;
        final int cap;
        final int quota;
        /** 配额到顶后的硬上限：留空号，不再顶到 100% 号源。 */
        final int hardCap;
        final List<Seat> seats;
        final AtomicInteger booked = new AtomicInteger();

        Cell(Unit unit, int startMin, int endMin, int cap, int quota, int hardCap, List<Seat> seats) {
            this.unit = unit;
            this.startMin = startMin;
            this.endMin = endMin;
            this.cap = cap;
            this.quota = quota;
            this.hardCap = hardCap;
            this.seats = seats;
        }
    }

    private final LocalDate date;
    private final List<Cell> cells = new CopyOnWriteArrayList<>();
    private final Map<Long, Cell> bySchedule = new ConcurrentHashMap<>();
    private final Map<Long, Seat> bySlot = new ConcurrentHashMap<>();
    private final int quotaTotal;

    private OpdDayBoard(LocalDate date, List<Cell> cells, int quotaTotal) {
        this.date = date;
        for (Cell c : cells) {
            this.cells.add(c);
            bySchedule.put(c.unit.scheduleId(), c);
            for (Seat s : c.seats) {
                if (s.slotId > 0) {
                    bySlot.put(s.slotId, s);
                }
            }
        }
        this.quotaTotal = quotaTotal;
    }

    /**
     * 按当天排班建看板。
     *
     * @param fillPercent 兜底目标使用率（%）；实际按科室热度档在 {@code DeptHeat} 区间内随机
     * @param floor       每个班次至少挂出去的号数（医生别整天挂零）
     * @param ceiling     每个班次最多按多少号做目标（不会超过 HIS 的号源上限）
     * @param hardRatio   配额到顶后的硬上限系数（0.9 = 留 10% 空号，不再顶到 100% 约满）
     */
    public static OpdDayBoard of(LocalDate date, List<Unit> units, int fillPercent, int floor, int ceiling,
                                 double hardRatio) {
        double ratio = Math.max(0.0, Math.min(1.0, hardRatio));
        int lo = Math.max(1, floor);
        int hi = Math.max(lo, Math.min(ceiling, SHIFT_SOURCE_MAX));
        Map<Long, Cell> built = new LinkedHashMap<>();
        for (Unit u : units) {
            if (u == null || u.scheduleId() <= 0 || u.doctorId() <= 0) {
                continue;
            }
            int start = timeOf(u.startTime(), 0);
            int end = timeOf(u.endTime(), 24 * 60);
            List<Segment> segs = u.segments() == null ? List.of() : u.segments();
            int cap;
            int used;
            if (segs.isEmpty()) {
                cap = Math.max(1, u.totalSource() > 0 ? u.totalSource() : SHIFT_SOURCE_MAX);
                used = Math.max(0, u.usedSource());
            } else {
                cap = 0;
                used = 0;
                for (Segment s : segs) {
                    cap += Math.max(1, s.totalSource());
                    used += Math.max(0, s.usedSource());
                }
                if (cap <= 0) {
                    cap = SHIFT_SOURCE_MAX;
                }
            }
            // 目标使用率按科室热度档随机：大科 70~90%、普通 50~70%、低频 20~40%
            int percent = DeptHeat.of(u.deptName()).randomPercent(SimRand.r());
            int quota = Math.max(1, Math.min(cap, Math.max(lo, Math.min(hi,
                    (int) Math.round(cap * percent / 100.0)))));
            // 硬上限不低于配额、不超过号源的 hardRatio：留给少量超时号，其余空着不约满
            int hardCap = Math.max(quota, Math.min(cap, (int) Math.round(cap * ratio)));
            List<Seat> seats = new ArrayList<>();
            if (segs.isEmpty()) {
                seats.add(new Seat(0, u.startTime(), start, cap, used));
            } else {
                for (Segment s : segs) {
                    seats.add(new Seat(s.slotId(), s.startTime(), timeOf(s.startTime(), start),
                            Math.max(1, s.totalSource()), s.usedSource()));
                }
            }
            Cell cell = new Cell(u, start, end, cap, quota, hardCap, seats);
            cell.booked.set(Math.max(0, Math.min(used, cap)));
            built.put(u.scheduleId(), cell);
        }
        int totalQuota = built.values().stream().mapToInt(c -> c.quota).sum();
        return new OpdDayBoard(date, new ArrayList<>(built.values()), totalQuota);
    }

    public LocalDate date() {
        return date;
    }

    /** 当天所有班次的目标号量：门诊量按它来配并发，不再拍脑袋写 42。 */
    public int quotaTotal() {
        return quotaTotal;
    }

    public int cellCount() {
        return cells.size();
    }

    /**
     * 取一个号段。
     *
     * @param deptId   限定的科室（换号段不跨科）；null 表示全院
     * @param excluded 已经撞到约满的号段，别在本轮里反复撞
     */
    public SlotInfo pick(Long deptId, Set<Long> excluded) {
        return pick(deptId, excluded, 0);
    }

    /**
     * 带性别口径的取号：复诊患者性别已经定了，号源要挑收得下这个性别的科室
     * （男患者挂进妇科，HIS 结诊时会按「妇科仅适用于女患者」把整份病历否掉）。
     *
     * @param gender 1-男 2-女；0 或其它值表示不限
     */
    public SlotInfo pick(Long deptId, Set<Long> excluded, int gender) {
        if (cells.isEmpty()) {
            return null;
        }
        int now = nowMin();
        Set<Long> ex = excluded == null ? Set.of() : excluded;
        // 先按配额分配（每个班次都有保底号量），全到配额了再放开到 HIS 的号源上限：
        // 后者是「还有空号，别让患者白跑」，前者保证分布均匀，两者都用完才算真的没号。
        Cell cell = choose(deptId, ex, now, true, gender);
        if (cell == null) {
            cell = choose(deptId, ex, now, false, gender);
        }
        if (cell == null) {
            return null;
        }
        Seat seat = seatOf(cell, ex, now);
        if (seat == null) {
            return null;
        }
        return new SlotInfo(cell.unit.scheduleId(), seat.slotId, seat.slotTime,
                cell.unit.deptId(), cell.unit.deptName(), cell.unit.doctorId(), cell.unit.doctorName());
    }

    /** 指定科室的取号（门诊输液这类固定归口科室用），不限当前班次。 */
    public SlotInfo pickForDept(long deptId) {
        return pick(deptId, Set.of());
    }

    /**
     * 按缺口加权挑班次。
     *
     * <p>权重 = 缺口 × 时段系数（开诊中 3、两小时内开诊 2、其余 1）。
     * 只按缺口不加系数，早上还没开门时就会把下午的号先挂掉；
     * 只按时段不看缺口，热门科室会一直被挑中——两者都要。
     */
    private Cell choose(Long deptId, Set<Long> excluded, int now, boolean softQuota, int gender) {
        List<Cell> candidates = new ArrayList<>();
        long total = 0;
        for (Cell c : cells) {
            if (deptId != null && c.unit.deptId() != deptId) {
                continue;
            }
            // 性别口径：妇科/产科这类科室在 DeptProfile 里男占比为 0，直接跳过
            if (gender > 0 && !DeptProfile.of(c.unit.deptName()).acceptsGender(gender)) {
                continue;
            }
            int target = softQuota ? c.quota : c.hardCap;
            int deficit = target - c.booked.get();
            if (deficit <= 0 || !hasSeat(c, excluded)) {
                continue;
            }
            int factor = phaseFactor(c, now);
            total += (long) deficit * factor;
            candidates.add(c);
        }
        if (candidates.isEmpty() || total <= 0) {
            return null;
        }
        long r = Math.floorMod(SimRand.r().nextLong(), total);
        for (Cell c : candidates) {
            int target = softQuota ? c.quota : c.hardCap;
            long w = (long) (target - c.booked.get()) * phaseFactor(c, now);
            r -= w;
            if (r < 0) {
                return c;
            }
        }
        return candidates.get(candidates.size() - 1);
    }

    private int phaseFactor(Cell c, int now) {
        if (now >= c.startMin && now <= c.endMin) {
            return 3;
        }
        if (now < c.startMin) {
            return c.startMin - now <= 120 ? 2 : 1;
        }
        return 1;
    }

    private boolean hasSeat(Cell c, Set<Long> excluded) {
        for (Seat s : c.seats) {
            if (!s.full && !(s.slotId > 0 && excluded.contains(s.slotId)) && s.booked.get() < s.cap) {
                return true;
            }
        }
        return false;
    }

    /** 班次内挑号段：离现在越近的号段越可能被选中（患者到了就在附近时段看）。 */
    private Seat seatOf(Cell c, Set<Long> excluded, int now) {
        List<Seat> open = new ArrayList<>();
        long total = 0;
        for (Seat s : c.seats) {
            if (s.full || s.booked.get() >= s.cap) {
                continue;
            }
            if (s.slotId > 0 && excluded.contains(s.slotId)) {
                continue;
            }
            // 距离权重：0 分钟 1000，60 分钟 500，240 分钟 200 —— 近的先满，远的留作后手
            int gap = s.timeMin > 0 ? Math.abs(s.timeMin - now) : 0;
            int w = Math.max(50, 1000 - gap * 3);
            total += w;
            open.add(s);
        }
        if (open.isEmpty()) {
            return null;
        }
        if (open.size() == 1) {
            return open.get(0);
        }
        long r = Math.floorMod(SimRand.r().nextLong(), total);
        for (Seat s : open) {
            int gap = s.timeMin > 0 ? Math.abs(s.timeMin - now) : 0;
            r -= Math.max(50, 1000 - gap * 3);
            if (r < 0) {
                return s;
            }
        }
        return open.get(open.size() - 1);
    }

    /** 挂号成功：把这一次记到班次与号段上，下一次分配就知道这里已经有人了。 */
    public void commit(SlotInfo slot) {
        if (slot == null) {
            return;
        }
        Cell c = bySchedule.get(slot.scheduleId());
        if (c == null) {
            return;
        }
        c.booked.incrementAndGet();
        if (slot.slotId() > 0) {
            Seat s = bySlot.get(slot.slotId());
            if (s != null && s.booked.incrementAndGet() >= s.cap) {
                s.full = true;
            }
        } else {
            // 没有号段：这条排班上第一个还没满的号段算扣掉一个
            for (Seat s : c.seats) {
                if (!s.full && s.booked.incrementAndGet() >= s.cap) {
                    s.full = true;
                    break;
                }
                if (!s.full) {
                    break;
                }
            }
        }
    }

    /** HIS 回「该时段号源已约满」：把这个号段摘掉，别让下一个患者再撞它。 */
    public void markFull(SlotInfo slot) {
        if (slot == null) {
            return;
        }
        if (slot.slotId() > 0) {
            Seat s = bySlot.get(slot.slotId());
            if (s != null) {
                s.full = true;
            }
            return;
        }
        Cell c = bySchedule.get(slot.scheduleId());
        if (c != null) {
            for (Seat s : c.seats) {
                if (!s.full) {
                    s.full = true;
                    break;
                }
            }
        }
    }

    /**
     * 这次挂号的来源：窗口 / 自助机 / 网上 / 预约。
     *
     * <p>三甲门诊的号七成是提前约走的，窗口只占一小半；仿真如果一律写「窗口挂号」，
     * 预约看板上就一条预约都看不到。已经收班的班次按「预约取号」记（迟到患者凭预约来，
     * 真实门诊也是这么处理），其余按真实占比抽。
     */
    public int registSource(SlotInfo slot) {
        int t = timeOf(slot == null ? "" : slot.slotTime(), -1);
        if (t > 0 && t < nowMin() - 30) {
            return 4;
        }
        int r = SimRand.r().nextInt(100);
        if (r < 35) {
            return 1;
        }
        if (r < 50) {
            return 2;
        }
        if (r < 62) {
            return 3;
        }
        return 4;
    }

    /** 看板现状：观察台与日志用，说明「今天开了多少班、该挂多少、已经挂了多少」。 */
    public Map<String, Object> stats() {
        int used = 0;
        int covered = 0;
        int capped = 0;
        Set<Long> doctors = new LinkedHashSet<>();
        for (Cell c : cells) {
            int b = c.booked.get();
            used += b;
            if (b > 0) {
                covered++;
            }
            if (b >= c.quota) {
                capped++;
            }
            doctors.add(c.unit.doctorId());
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("date", date == null ? null : date.toString());
        m.put("units", cells.size());
        m.put("doctors", doctors.size());
        m.put("quota", quotaTotal);
        m.put("used", used);
        m.put("covered", covered);
        m.put("quotaMet", capped);
        m.put("fillRate", quotaTotal <= 0 ? 0 : Math.round(used * 1000.0 / quotaTotal) / 10.0);
        return m;
    }

    /** 重铺后打一行能对上的话：多少班、多少医生、目标多少号。 */
    public void logSummary() {
        Map<String, Object> s = stats();
        log.info("门诊当班看板 {}：{} 个出诊单元 / {} 位医生，目标号量 {} 个（已挂 {}）",
                s.get("date"), s.get("units"), s.get("doctors"), s.get("quota"), s.get("used"));
    }

    /**
     * 只保留这些科室的号源。
     *
     * <p>开诊前要核一遍「这个科今天有没有分诊护士能签到」：没有分诊台的科室放出去的号
     * 到了签到那步必然失败，等于制造假单。宁可这个科今天不接诊，也不放签不了的号。
     */
    public int retainDepts(Collection<Long> deptIds) {
        if (deptIds == null || deptIds.isEmpty()) {
            return 0;
        }
        List<Cell> drop = new ArrayList<>();
        for (Cell c : cells) {
            if (!deptIds.contains(c.unit.deptId())) {
                drop.add(c);
            }
        }
        for (Cell c : drop) {
            cells.remove(c);
            bySchedule.remove(c.unit.scheduleId());
            for (Seat s : c.seats) {
                if (s.slotId > 0) {
                    bySlot.remove(s.slotId);
                }
            }
        }
        return drop.size();
    }

    /** 科室 → 当天班次数（开诊就绪清单用）。 */
    public Map<Long, Integer> deptUnitCounts() {
        Map<Long, Integer> out = new LinkedHashMap<>();
        for (Cell c : cells) {
            out.merge(c.unit.deptId(), 1, Integer::sum);
        }
        return out;
    }

    /** 科室 → 当天排了诊室的班次数（诊室没分配，说明分诊台喊不出诊室号）。 */
    public Map<Long, Integer> deptRoomCounts() {
        Map<Long, Integer> out = new LinkedHashMap<>();
        for (Cell c : cells) {
            if (c.unit.roomName() != null && !c.unit.roomName().isBlank()) {
                out.merge(c.unit.deptId(), 1, Integer::sum);
            }
        }
        return out;
    }

    private static int nowMin() {
        LocalTime t = LocalTime.now();
        return t.getHour() * 60 + t.getMinute();
    }

    /** HH:mm → 分钟；解析不了返回兜底值。 */
    private static int timeOf(String hhmm, int fallback) {
        if (hhmm == null || hhmm.isBlank() || hhmm.length() < 4) {
            return fallback;
        }
        int colon = hhmm.indexOf(':');
        try {
            int h = Integer.parseInt(colon > 0 ? hhmm.substring(0, colon).trim() : hhmm.substring(0, 2));
            int m = colon > 0 && hhmm.length() >= colon + 3
                    ? Integer.parseInt(hhmm.substring(colon + 1, colon + 3)) : 0;
            if (h < 0 || h > 24 || m < 0 || m > 59) {
                return fallback;
            }
            return h * 60 + m;
        } catch (RuntimeException e) {
            return fallback;
        }
    }
}
