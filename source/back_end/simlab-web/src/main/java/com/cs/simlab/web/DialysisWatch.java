package com.cs.simlab.web;

import com.cs.simlab.biz.config.BizSimProperties;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 血液净化节拍器：启动先探一轮，之后每 N 分钟叫一次 {@link DialysisSimService#sweep()}。
 */
@Component
public class DialysisWatch {

    private static final Logger log = LoggerFactory.getLogger(DialysisWatch.class);

    /** 启动阶段最多追问岗位池多少次（10 × 20 秒 ≈ 3 分钟）。 */
    private static final int BOOT_POLLS = 10;

    private final DialysisSimService dialysisSim;
    private final BizSimProperties props;
    private final SimTickScheduler ticker;
    private volatile int bootPolled;

    public DialysisWatch(DialysisSimService dialysisSim, BizSimProperties props, SimTickScheduler ticker) {
        this.dialysisSim = dialysisSim;
        this.props = props;
        this.ticker = ticker;
    }

    @PostConstruct
    public void start() {
        BizSimProperties.Dialysis cfg = props.getDialysis();
        if (!cfg.isEnabled()) {
            log.info("血透闭环未启用（dialysis.enabled=false）");
            return;
        }
        if (!cfg.isAuto()) {
            log.info("血透闭环已启用但不自动跑（dialysis.auto=false）");
            return;
        }
        long first = Math.max(0, cfg.getFirstDelaySeconds());
        long tickSec = Math.max(1, cfg.getTickMinutes()) * 60L;
        long pollSec = Math.max(1, cfg.getPoolPollSeconds());
        ticker.registerAdaptive("dialysis", first, tickSec, () -> {
            try {
                if (!dialysisSim.poolReady() && bootPolled < BOOT_POLLS) {
                    bootPolled++;
                    log.debug("血透闭环等岗位池就绪（第 {} 次追问）", bootPolled);
                    return pollSec;
                }
                bootPolled = 0;
                dialysisSim.sweep();
            } catch (Exception e) {
                bootPolled = 0;
                log.debug("血透闭环巡检异常：{}", e.getMessage());
            }
            return tickSec;
        });
        log.info("血透闭环已启用：启动后 {} 秒先推一轮，岗位池未就绪每 {} 秒追问，之后每 {} 分钟巡一次",
                first, pollSec, Math.max(1, cfg.getTickMinutes()));
    }
}
