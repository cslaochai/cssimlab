package com.cs.simlab.web;

import com.cs.simlab.biz.config.BizSimProperties;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 危急值闭环办理的节拍器：每 N 分钟叫一次 {@link JourneyService#sweepCriticalValues()}。
 *
 * <p>巡的是 HIS 里待接收/已接收未处置的危急值，动作用池内临床持权账号真实调接收/处置接口，
 * 待办闭环由 HIS 落账。观察台只读，不暴露手动办理按钮。
 */
@Component
public class CriticalValueWatch {

    private static final Logger log = LoggerFactory.getLogger(CriticalValueWatch.class);

    private final JourneyService journey;
    private final BizSimProperties props;
    private final SimTickScheduler ticker;

    public CriticalValueWatch(JourneyService journey, BizSimProperties props, SimTickScheduler ticker) {
        this.journey = journey;
        this.props = props;
        this.ticker = ticker;
    }

    @PostConstruct
    public void start() {
        BizSimProperties.Journey cfg = props.getJourney();
        if (!cfg.isCriticalValueWatch()) {
            log.info("危急值闭环办理未启用（critical-value-watch=false）");
            return;
        }
        long minutes = Math.max(1, cfg.getCriticalValueWatchMinutes());
        ticker.registerFixed("critical-value", minutes * 60, minutes * 60, () -> {
            try {
                journey.sweepCriticalValues();
            } catch (Exception e) {
                log.debug("危急值闭环办理异常：{}", e.getMessage());
            }
        });
        log.info("危急值闭环办理已启用：每 {} 分钟扫一次待处理危急值（单轮上限 {} 条）",
                minutes, cfg.getCriticalValueWatchMaxPerSweep());
    }
}