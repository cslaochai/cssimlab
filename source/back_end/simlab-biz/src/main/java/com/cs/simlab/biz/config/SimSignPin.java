package com.cs.simlab.biz.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 签名 PIN 的唯一取值。
 *
 * <p>取值来源是 <b>HIS 侧的配置</b>，不是库里的证书哈希：dev 的
 * {@code his-web/application-dev.yml} 开着统一口令模式
 * （{@code his.sign.pin-locked=true} / {@code his.sign.pin-fixed-value=246810}），
 * 这时 HIS 只把传入的 PIN 与这个固定值逐字比对，完全不看 {@code sys_sign_cert.pin_hash}。
 * 所以仿真这边一旦与它不一致，表现就是「签名 PIN 错误，无法完成签名」，而且只在
 * PIN 免输入窗口过期后才暴露——窗口内签名不校验 PIN，很容易被误判成「修好了」。
 *
 * <p>改 {@link #VALUE} 的唯一依据是 HIS 的 {@code pin-fixed-value}；HIS 改值，这里必须同步。
 *
 * <p>为什么不让配置随手覆盖：仿真账号是批量建的、证书是批量签发的，只要允许出现第二个值，
 * 就会出现「某张证书签不了、每轮巡检报一次签名 PIN 错误」的老问题。所以这里把配置只当提示：
 * 配错不回落到错误值，统一按 {@link #VALUE} 执行并告警。
 */
public final class SimSignPin {

    private static final Logger log = LoggerFactory.getLogger(SimSignPin.class);

    /** 统一签名 PIN：全系统只此一个取值，禁止在别处再写 PIN 字面量。对齐 HIS dev 的 pin-fixed-value。 */
    public static final String VALUE = "246810";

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
                log.warn("签名 PIN 被配成 {}，与 HIS pin-fixed-value（{}）不一致，已按统一值执行（请改配置）", configured, VALUE);
            }
        }
        return VALUE;
    }
}
