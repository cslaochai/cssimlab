package com.cs.simlab.biz.journey;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ConcurrentLinkedDeque;

/**
 * 可复诊患者池：走完一次门诊的老患者留在这里，下一轮直接调档复诊。
 *
 * <p>门诊链路原来的做法是每轮都用 {@code PersonaFactory} 造一个新人，
 * 于是患者档案一直涨、就诊次不涨——28 万档案对 2 千条就诊就是那么来的。
 * 池子把「建了就要用」变成硬约束：新建的患者跑完必须入池，之后优先从池里取。
 *
 * <p>池子现在还有第二个职责：<b>存量患者预载</b>。只装本进程新建的几百个人，
 * 一天最多跑出 700 人次，全院 200 个出诊单元的号源根本铺不满，看板上就是
 * 「很多医生有班、却一个号都没有」。真实门诊是存量患者反复来，所以启动时
 * 从 HIS 拉一批既有档案进池（{@code warmPatientCount}），门诊量才撑得起来。
 *
 * <p>同一患者一天最多看 {@code maxVisitsPerPatientPerDay} 次：
 * 上午内科、下午皮肤科是真实存在的；但一天刷十次同一个人的号，比空壳档案更像假数据。
 */
public final class PatientPool {

    /** 上限：预载 + 新建的总量，够一天 3000 人次分摊即可，不必把全院患者都记住。 */
    private static final int MAX = 4000;

    private final ConcurrentLinkedDeque<ReusedPatient> items = new ConcurrentLinkedDeque<>();
    /** 每个患者当天已被取用的次数：跨天自动清零。 */
    private final java.util.Map<Long, DayUse> usedToday = new java.util.concurrent.ConcurrentHashMap<>();

    /** 当天就诊次数。 */
    private record DayUse(LocalDate date, int count) {
    }

    public int size() {
        return items.size();
    }

    /** 入池；同一 patientId 只留一份，超过上限从队头丢最老的。 */
    public void offer(ReusedPatient p) {
        if (p == null || p.patientId() <= 0) {
            return;
        }
        for (ReusedPatient e : items) {
            if (e.patientId() == p.patientId()) {
                return;
            }
        }
        items.addLast(p);
        while (items.size() > MAX) {
            items.pollFirst();
        }
    }

    /** 预载既有患者：只在启动时空池时灌一次，顺序无所谓（取用是随机的）。 */
    public int seed(Collection<ReusedPatient> patients) {
        if (patients == null || patients.isEmpty()) {
            return 0;
        }
        int before = items.size();
        for (ReusedPatient p : patients) {
            offer(p);
        }
        return items.size() - before;
    }

    /**
     * 随机取一个「今天还没看够次数」的患者；全都看够了或池空返回 null，由调用方转建档。
     */
    public ReusedPatient next(Random random, LocalDate today) {
        return next(random, today, 2);
    }

    /**
     * @param perDayLimit 同一患者当天最多看几次（&lt;=0 按 1 处理）
     */
    public ReusedPatient next(Random random, LocalDate today, int perDayLimit) {
        if (items.isEmpty()) {
            return null;
        }
        int limit = Math.max(1, perDayLimit);
        List<ReusedPatient> available = new ArrayList<>();
        for (ReusedPatient p : items) {
            DayUse u = usedToday.get(p.patientId());
            if (u == null || !today.equals(u.date()) || u.count() < limit) {
                available.add(p);
            }
        }
        if (available.isEmpty()) {
            return null;
        }
        ReusedPatient pick = available.get(random.nextInt(available.size()));
        usedToday.compute(pick.patientId(), (k, v) ->
                (v == null || !today.equals(v.date())) ? new DayUse(today, 1) : new DayUse(today, v.count() + 1));
        return pick;
    }

    public List<ReusedPatient> snapshot() {
        return new ArrayList<>(items);
    }

    /**
     * 预热存量在途号计数：进程重启/重铺时，按 HIS 已有的在途号回填当日已用次数，
     * 避免内存计数丢失后把同一患者在同一天反复再约一遍。
     *
     * @param patientId 患者ID
     * @param date      就诊日
     * @param count     该患者当日已有在途号数量（已有的次数取大值，不覆盖）
     */
    public void preloadUsage(Long patientId, LocalDate date, int count) {
        if (patientId == null || date == null || count <= 0) {
            return;
        }
        usedToday.compute(patientId, (k, v) ->
                v != null && date.equals(v.date()) ? new DayUse(date, Math.max(v.count(), count))
                        : new DayUse(date, count));
    }
}
