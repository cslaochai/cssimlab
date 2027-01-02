package com.cs.simlab.biz.persona;

import java.util.Random;

/**
 * 门诊科室热度分层：决定当天看板的目标使用率与预约簿号量。
 *
 * <p>真实门诊不是所有科室都约满：呼吸/消化/心内这类大科号源紧张，发热/肠道/感染、
 * 医美/心理/睡眠/生殖这类小众科室本来就门可罗雀。仿真如果按同一个固定比例铺号，
 * 看板上就会出现「感染门诊也全部约满」这种一眼假的现象。这里按科室名归三档：
 * <ul>
 *   <li>{@link #HOT} 大科/常见病：目标使用率 70~90%；</li>
 *   <li>{@link #NORMAL} 普通外科/妇产/一般专科：50~70%；</li>
 *   <li>{@link #LOW} 感染性与小众专科：20~40%。</li>
 * </ul>
 * 同一档内每个出诊单元再随机抽一个百分数，避免同科室班次齐刷刷挂同一个数。
 */
public enum DeptHeat {

    /** 大科/常见病：号源紧张。 */
    HOT(70, 90, 1.0),
    /** 普通外科/妇产/一般专科。 */
    NORMAL(50, 70, 0.7),
    /** 感染性与小众专科：本来就少人挂。 */
    LOW(20, 40, 0.4);

    private final int minPercent;
    private final int maxPercent;
    /** 预约簿号量系数：相对普通单元（appoint-per-unit）放几成。 */
    private final double bookFactor;

    DeptHeat(int minPercent, int maxPercent, double bookFactor) {
        this.minPercent = minPercent;
        this.maxPercent = maxPercent;
        this.bookFactor = bookFactor;
    }

    /** 该档内随机一个目标使用率（%）。 */
    public int randomPercent(Random r) {
        return minPercent + r.nextInt(maxPercent - minPercent + 1);
    }

    /** 预约簿号量系数：热门科按满额，小众科打折。 */
    public double bookFactor() {
        return bookFactor;
    }

    /**
     * 按科室名归热度档。先命中低频关键词归 {@link #LOW}，再命中大科关键词归 {@link #HOT}，
     * 其余落 {@link #NORMAL}。名字带「门诊/病区/专家」等后缀不影响包含匹配。
     */
    public static DeptHeat of(String deptName) {
        if (deptName == null || deptName.isBlank()) {
            return NORMAL;
        }
        String n = deptName.trim();
        for (String kw : LOW_KEYWORDS) {
            if (n.contains(kw)) {
                return LOW;
            }
        }
        for (String kw : HOT_KEYWORDS) {
            if (n.contains(kw)) {
                return HOT;
            }
        }
        return NORMAL;
    }

    /** 感染性与小众专科：发热/肠道/感染/肝病/医美/心理/睡眠/生殖/儿保/体检。 */
    private static final String[] LOW_KEYWORDS = {
            "发热", "肠道", "感染", "肝炎", "肝病", "传染病",
            "美容", "整形", "心理", "精神", "睡眠", "生殖", "儿保", "儿童保健", "体检"
    };

    /** 大科/常见病：内科、全科、儿科、骨科、皮肤、口腔、眼耳鼻喉、妇产、中医针灸推拿、老年病。 */
    private static final String[] HOT_KEYWORDS = {
            "内科", "全科", "小儿", "骨科", "皮肤", "口腔", "眼", "耳鼻喉",
            "妇", "外科", "中医", "针灸", "推拿", "老年"
    };
}
