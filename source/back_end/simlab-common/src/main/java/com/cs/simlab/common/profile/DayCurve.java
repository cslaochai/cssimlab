package com.cs.simlab.common.profile;

import java.time.LocalTime;
import java.util.Map;

/**
 * 门诊日内曲线：把「稳态每秒请求数」乘以当前时段的权重。
 *
 * <p>权重取自真实门诊的到达分布（上午 9-11 点是绝对高峰），不是均匀分布。
 * 均匀造数在界面上看起来就像「半夜也在排长队」，一眼假。
 */
public final class DayCurve {

    /** 24 个时点权重，峰值 1.0（9-11 点），夜间 0.03。 */
    private static final double[] WEIGHTS = {
            0.03, 0.03, 0.03, 0.03, 0.03, 0.05,
            0.10, 0.30, 0.75, 1.00, 1.00, 0.90,
            0.45, 0.35, 0.70, 0.95, 0.85, 0.55,
            0.30, 0.15, 0.08, 0.05, 0.04, 0.03
    };

    private DayCurve() {
    }

    public static double weight(LocalTime time) {
        return WEIGHTS[time.getHour()];
    }

    /** 当前时刻的峰值倍数，供看板展示「现在按几成负荷在跑」。 */
    public static Map<String, Object> describe() {
        LocalTime now = LocalTime.now();
        return Map.of("hour", now.getHour(), "weight", weight(now));
    }
}
