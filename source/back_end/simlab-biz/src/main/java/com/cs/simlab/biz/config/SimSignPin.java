package com.cs.simlab.biz.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 签名 PIN 的唯一取值。
 *
 * <p>全库（623 张 CA 证书）的签名 PIN 已在 2026-12-21 统一为 246813；仿真侧每一次签名
 * （检验审核、检查审核、报告签发、手术审批、病历提交）都只能用这一个值。
 *
 * <p>为什么不用「配置什么用什么」：仿真账号是批量建的，证书是批量签发的，只要允许出现第二个值，
 * 就会出现「某张证书签不了、每轮巡检报一次签名 PIN 错误」的老问题（2026-12-21 那次就是两张
 * 证书的 PIN 漂了）。所以这里把配置只当提示：配错不回落到错误值，统一按 {@link #VALUE} 执行并告警。
 */
public final class SimSignPin {

    private static final Logger log = LoggerFactory.getLogger(SimSignPin.class);

    /** 统一签名 PIN：全系统只此一个取值，禁止在别处再写 PIN 字面量。 */
    public static final String VALUE = "246813";

    /** HIS 的系统初始口令：拿它当签名 PIN 会被 HIS 拒签（"仍是初始口令"），所以不允许配成它。 */
    private static final String HIS_INITIAL_PASSWORD = "123456";

    private SimSignPin() {
    }

    /**
     * 归一化配置值：空 → 统一值；配成初始口令或别的值 → 统一值 + 一条告警。
     *
     * @param configured application.yml 里 {@code cs-sim.journey.sign-pin} 的取值
     * @return 始终是 {@link #VALUE}
     */
    public static String of(String configured) {
        if (configured != null && !configured.isBlank() && !VALUE.equals(configured)) {
            if (HIS_INITIAL_PASSWORD.equals(configured)) {
                log.warn("签名 PIN 被配成 HIS 初始口令 {}（会被拒签），已按统一值 {} 执行", configured, VALUE);
            } else {
                log.warn("签名 PIN 被配成 {}，与全库统一值 {} 不一致，已按统一值执行（请改配置）", configured, VALUE);
            }
        }
        return VALUE;
    }
}
