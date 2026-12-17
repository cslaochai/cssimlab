package com.cs.simlab.biz.journey;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 住院日计划：给每位在院仿真患者按「收治科室标准住院日 / 临床路径日数」抽一个计划住院日，
 * 倒推错峰入院时刻，并把计划出院时刻落在真实的出院窗口里。
 *
 * <p>为什么不再用一个固定小时数（原 discharge-after-hours=192）：三甲医院的住院日从来不是人人相等——
 * 同科室既有 3~5 天就出院的轻症，也有沿标准路径 7~10 天出院的典型患者，还有合并症/康复期拖到
 * 一个月上下的。固定值会造出「全员同一天入院、同一天出院」的假数据，也看不出病区间周转差异。
 *
 * <p>混合分布（与科室标准日 base 挂钩）：
 * <ul>
 *   <li>15% 短住院：3~5 天（轻症、术后恢复快）；</li>
 *   <li>55% 典型住院：0.8~1.2 × base；</li>
 *   <li>22% 长住院：1.4~2.0 × base；</li>
 *   <li>8%  超长住院：2.2~3.2 × base（一个月上下，封顶 45 天）。</li>
 * </ul>
 *
 * <p>入院时刻按「已住院时长 U ∈ [0, 计划住院日) 均匀抽样」回填到过去：
 * 稳态下在院患者的入院日期自然铺开在最近 1~45 天，而不是全挤在今天。
 */
public final class WardStayPlan {

    private WardStayPlan() {
    }

    /** 各科室标准住院日（天）：对齐三甲平均住院日口径，未列出的走默认 9 天。 */
    private static final Map<String, Integer> DEPT_STD_DAYS = Map.ofEntries(
            Map.entry("心血管内科", 9), Map.entry("心内科", 9), Map.entry("呼吸内科", 10),
            Map.entry("消化内科", 9), Map.entry("神经内科", 12), Map.entry("内分泌科", 9),
            Map.entry("肾内科", 11), Map.entry("血液内科", 12), Map.entry("肿瘤科", 14),
            Map.entry("普外科", 8), Map.entry("肝胆外科", 9), Map.entry("胃肠外科", 8),
            Map.entry("骨科", 12), Map.entry("神经外科", 14), Map.entry("心胸外科", 12),
            Map.entry("泌尿外科", 8), Map.entry("妇产科", 6), Map.entry("妇科", 6),
            Map.entry("产科", 5), Map.entry("儿科", 6), Map.entry("新生儿科", 8),
            Map.entry("康复医学科", 21), Map.entry("老年病科", 14), Map.entry("感染科", 11),
            Map.entry("感染性疾病科", 11), Map.entry("重症医学科", 10), Map.entry("眼科", 5),
            Map.entry("耳鼻喉科", 6), Map.entry("口腔科", 5), Map.entry("皮肤科", 8),
            Map.entry("中医科", 10), Map.entry("烧伤科", 14), Map.entry("精神科", 21)
    );

    private static final int DEFAULT_STD_DAYS = 9;
    private static final int MIN_LOS_DAYS = 2;
    private static final int MAX_LOS_DAYS = 45;

    /** 科室标准住院日（天）。 */
    public static int stdDays(String deptName) {
        if (deptName == null || deptName.isBlank()) {
            return DEFAULT_STD_DAYS;
        }
        for (Map.Entry<String, Integer> e : DEPT_STD_DAYS.entrySet()) {
            if (deptName.contains(e.getKey())) {
                return e.getValue();
            }
        }
        return DEFAULT_STD_DAYS;
    }

    /**
     * 抽一个计划住院日（天）。
     *
     * @param deptName         收治科室名
     * @param pathwayTotalDays 已入临床路径的标准日数（未入径传 0）
     */
    public static int plannedLosDays(String deptName, int pathwayTotalDays) {
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        int deptStd = stdDays(deptName);
        int base = pathwayTotalDays >= 2 ? Math.max(deptStd, pathwayTotalDays) : deptStd;
        double p = rnd.nextDouble();
        int los;
        if (p < 0.15) {
            los = rnd.nextInt(3, 6);
        } else if (p < 0.70) {
            los = (int) Math.round(base * (0.8 + rnd.nextDouble() * 0.4));
        } else if (p < 0.92) {
            los = (int) Math.round(base * (1.4 + rnd.nextDouble() * 0.6));
        } else {
            los = (int) Math.round(base * (2.2 + rnd.nextDouble() * 1.0));
        }
        return Math.max(MIN_LOS_DAYS, Math.min(MAX_LOS_DAYS, los));
    }

    /**
     * 错峰入院时刻：按计划住院日把入院时间回填到过去（已住院时长在 [0, 计划住院日) 内均匀抽样）。
     * 入院时刻归到白天（07:30~21:30）更像真账；未来时刻退回 30 分钟前。
     */
    public static LocalDateTime backdatedAdmitAt(LocalDateTime now, int plannedLosDays) {
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        int los = Math.max(1, plannedLosDays);
        double elapsedDays = rnd.nextDouble() * los;
        LocalDateTime at = now.minusMinutes(Math.round(elapsedDays * 24 * 60));
        if (at.getHour() < 7 || (at.getHour() == 7 && at.getMinute() < 30)) {
            LocalDateTime morning = at.toLocalDate().atTime(7, 30).plusMinutes(rnd.nextInt(0, 150));
            at = morning.isAfter(now) ? now.minusMinutes(30) : morning;
        } else if (at.getHour() >= 22) {
            at = at.toLocalDate().atTime(21, 30);
        }
        if (at.isAfter(now)) {
            at = now.minusMinutes(30);
        }
        return at.withSecond(0).withNano(0);
    }

    /**
     * 计划出院时刻：入院日期 + 计划住院日，落在出院窗口内——上午（70%，08:00~11:30）或下午（30%，14:00~16:30）。
     */
    public static LocalDateTime plannedDischargeAt(LocalDateTime admitAt, int plannedLosDays) {
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        int los = Math.max(1, plannedLosDays);
        LocalDate day = admitAt.toLocalDate().plusDays(los);
        int minuteOfDay = rnd.nextDouble() < 0.70
                ? 8 * 60 + rnd.nextInt(0, 211)
                : 14 * 60 + rnd.nextInt(0, 151);
        return day.atStartOfDay().plusMinutes(minuteOfDay);
    }

    /** 入径拿到路径日数后重定出院日：沿用原出院窗口时刻，只把日期换到 入院日 + 新计划住院日。 */
    public static LocalDateTime plannedDischargeAt(LocalDateTime admitAt, int plannedLosDays, LocalDateTime previous) {
        int los = Math.max(1, plannedLosDays);
        if (previous != null) {
            int minuteOfDay = previous.getHour() * 60 + previous.getMinute();
            boolean morningWindow = minuteOfDay >= 8 * 60 && minuteOfDay <= 12 * 60;
            boolean afternoonWindow = minuteOfDay >= 13 * 60 && minuteOfDay <= 17 * 60;
            if (morningWindow || afternoonWindow) {
                return admitAt.toLocalDate().plusDays(los).atStartOfDay().plusMinutes(minuteOfDay);
            }
        }
        return plannedDischargeAt(admitAt, los);
    }
}