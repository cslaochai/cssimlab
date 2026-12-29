package com.cs.simlab.web;

import com.cs.simlab.biz.config.BizSimProperties;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 病理闭环节拍器：启动先探一轮，之后每 N 分钟叫一次 {@link PathologySimService#sweep()}。
 */
@Component
public class PathologyWatch {

    private static final Logger log = LoggerFactory.getLogger(PathologyWatch.class);

    /** 启动阶段最多追问岗位池多少次（10 × 20 秒 ≈ 3 分钟）。 */
    private static final int BOOT_POLLS = 10;

    private final PathologySimService pathologySim;
    private final BizSimProperties props;
    private final SimTickScheduler ticker;
    private volatile int bootPolled;

    public PathologyWatch(PathologySimService pathologySim, BizSimProperties props, SimTickScheduler ticker) {
        this.pathologySim = pathologySim;
        this.props = props;
        this.ticker = ticker;
    }

    @PostConstruct
    public void start() {
        BizSimProperties.Pathology cfg = props.getPathology();
        if (!cfg.isEnabled()) {
            log.info("病理闭环未启用（pathology.enabled=false）");
            return;
        }
        if (!cfg.isAuto()) {
            log.info("病理闭环已启用但不自动跑（pathology.auto=false）");
            return;
        }
        long first = Math.max(0, cfg.getFirstDelaySeconds());
        long tickSec = Math.max(1, cfg.getTickMinutes()) * 60L;
        long pollSec = Math.max(1, cfg.getPoolPollSeconds());
        ticker.registerAdaptive("pathology", first, tickSec, () -> {
            try {
                if (!pathologySim.poolReady() && bootPolled < BOOT_POLLS) {
                    bootPolled++;
                    log.debug("病理闭环等岗位池就绪（第 {} 次追问）", bootPolled);
                    return pollSec;
                }
                bootPolled = 0;
                pathologySim.sweep();
            } catch (Exception e) {
                bootPolled = 0;
                log.debug("病理闭环巡检异常：{}", e.getMessage());
            }
            return tickSec;
        });
        log.info("病理闭环已启用：启动后 {} 秒先推一轮，岗位池未就绪每 {} 秒追问，之后每 {} 分钟巡一次",
                first, pollSec, Math.max(1, cfg.getTickMinutes()));
    }
}
