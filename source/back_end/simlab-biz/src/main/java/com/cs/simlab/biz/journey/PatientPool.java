package com.cs.simlab.biz.journey;

import java.time.LocalDate;
import java.util.ArrayList;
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
 * <p>池是进程内内存，进程重启后为空；此时允许按配额新建几个，很快又能靠复诊撑起来。
 */
public final class PatientPool {

    /** 上限：池子只是「可复诊人群」的样本，没必要把全院患者都记住。 */
    private static final int MAX = 500;

    private final ConcurrentLinkedDeque<ReusedPatient> items = new ConcurrentLinkedDeque<>();
    /** 每个患者最后一次被取用的日期：同一天只复诊一次，这是门诊的真实节奏。 */
    private final java.util.Map<Long, java.time.LocalDate> lastUsed = new java.util.concurrent.ConcurrentHashMap<>();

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

    /**
     * 随机取一个「今天还没来过」的患者；全都来过或池空返回 null，由调用方转建档。
     *
     * <p>同一天同一患者只安排一次就诊：一天刷十次同一个人的号，比空壳档案更像假数据。
     */
    public ReusedPatient next(Random random, LocalDate today) {
        if (items.isEmpty()) {
            return null;
        }
        List<ReusedPatient> available = new ArrayList<>();
        for (ReusedPatient p : items) {
            if (!today.equals(lastUsed.get(p.patientId()))) {
                available.add(p);
            }
        }
        if (available.isEmpty()) {
            return null;
        }
        ReusedPatient pick = available.get(random.nextInt(available.size()));
        lastUsed.put(pick.patientId(), today);
        return pick;
    }

    public List<ReusedPatient> snapshot() {
        return new ArrayList<>(items);
    }
}
