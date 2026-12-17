package com.cs.simlab.web;

import com.cs.simlab.biz.config.BizSimProperties;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * ICU 专科监护链路的节拍器：每 N 秒叫一次 {@link IcuService#sweep()}。
 *
 * <p>和其它链路一样只在服务端推进；观察台只读，不放开写操作按钮。
 */
@Component
public class IcuWatch {

    private static final Logger log = LoggerFactory.getLogger(IcuWatch.class);

    private final IcuService icuService;
    private final BizSimProperties props;
    private final SimTickScheduler ticker;

    public IcuWatch(IcuService icuService, BizSimProperties props, SimTickScheduler ticker) {
        this.icuService = icuService;
        this.props = props;
        this.ticker = ticker;
    }

    @PostConstruct
    public void start() {
        BizSimProperties.IcuWatch cfg = props.getIcuWatch();
        if (!cfg.isEnabled()) {
            log.info("ICU 专科监护链路未启用（icu-watch.enabled=false）");
            return;
        }
        if (!cfg.isAuto()) {
            log.info("ICU 专科监护链路已启用但不自动跑（icu-watch.auto=false）");
            return;
        }
        int seconds = Math.max(5, cfg.getTickSeconds());
        int delay = Math.max(1, cfg.getFirstDelaySeconds());
        ticker.registerFixed("icu", delay, seconds, () -> {
            try {
                icuService.sweep();
            } catch (Exception e) {
                log.debug("ICU 链路巡检异常：{}", e.getMessage());
            }
        });
        log.info("ICU 专科监护链路已启用：每 {} 秒巡一次，在科上限 {} 人，科室 {}",
                seconds, cfg.getMaxInIcu(), cfg.getDeptId());
    }
}