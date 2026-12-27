package com.cs.simlab.web;

import com.cs.simlab.biz.config.BizSimProperties;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 门诊就诊超时接管节拍器：每 N 分钟叫一次 {@link JourneyService#sweepStaleConsult()}。
 *
 * <p>只接管「叫号后长时间停在就诊中、活跃接诊循环已不在」的残留单，用经治医生本人补病历强结诊，
 * 把队列放通让下一位就诊。观察台只读，不放手动结诊按钮——积压由仿真自己按节拍消化。
 */
@Component
public class StaleConsultWatch {

    private static final Logger log = LoggerFactory.getLogger(StaleConsultWatch.class);

    private final JourneyService journey;
    private final BizSimProperties props;
    private final SimTickScheduler ticker;

    public StaleConsultWatch(JourneyService journey, BizSimProperties props, SimTickScheduler ticker) {
        this.journey = journey;
        this.props = props;
        this.ticker = ticker;
    }

    @PostConstruct
    public void start() {
        BizSimProperties.Journey cfg = props.getJourney();
        if (!cfg.isStaleConsultWatch()) {
            log.info("就诊超时接管未启用（stale-consult-watch=false）");
            return;
        }
        long minutes = Math.max(1, cfg.getStaleWatchIntervalMinutes());
        // 首次延后一轮：进程刚起时岗位池还在登录，先让门诊初始化走完。
        ticker.registerFixed("stale-consult", minutes * 60, minutes * 60, () -> {
            try {
                journey.sweepStaleConsult();
            } catch (Exception e) {
                log.debug("就诊超时接管异常：{}", e.getMessage());
            }
        });
        log.info("就诊超时接管已启用：每 {} 分钟扫一次，就诊超 {} 分钟未结诊的单每轮最多收口 {} 张",
                minutes, cfg.getStaleConsultMinutes(), cfg.getStaleWatchMaxPerSweep());
    }
}
