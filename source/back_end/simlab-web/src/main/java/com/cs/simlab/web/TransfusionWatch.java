package com.cs.simlab.web;

import com.cs.simlab.biz.config.BizSimProperties;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 输血闭环节拍器：启动先探一轮，之后每 N 分钟叫一次 {@link TransfusionSimService#sweep()}。
 */
@Component
public class TransfusionWatch {

    private static final Logger log = LoggerFactory.getLogger(TransfusionWatch.class);

    /** 启动阶段最多追问岗位池多少次（10 × 20 秒 ≈ 3 分钟）。 */
    private static final int BOOT_POLLS = 10;

    private final TransfusionSimService transfusionSim;
    private final BizSimProperties props;
    private final SimTickScheduler ticker;
    private volatile int bootPolled;

    public TransfusionWatch(TransfusionSimService transfusionSim, BizSimProperties props, SimTickScheduler ticker) {
        this.transfusionSim = transfusionSim;
        this.props = props;
        this.ticker = ticker;
    }

    @PostConstruct
    public void start() {
        BizSimProperties.Transfusion cfg = props.getTransfusion();
        if (!cfg.isEnabled()) {
            log.info("输血闭环未启用（transfusion.enabled=false）");
            return;
        }
        if (!cfg.isAuto()) {
            log.info("输血闭环已启用但不自动跑（transfusion.auto=false）");
            return;
        }
        long first = Math.max(0, cfg.getFirstDelaySeconds());
        long tickSec = Math.max(1, cfg.getTickMinutes()) * 60L;
        long pollSec = Math.max(1, cfg.getPoolPollSeconds());
        ticker.registerAdaptive("transfusion", first, tickSec, () -> {
            try {
                if (!transfusionSim.poolReady() && bootPolled < BOOT_POLLS) {
                    bootPolled++;
                    log.debug("输血闭环等岗位池就绪（第 {} 次追问）", bootPolled);
                    return pollSec;
                }
                bootPolled = 0;
                transfusionSim.sweep();
            } catch (Exception e) {
                bootPolled = 0;
                log.debug("输血闭环巡检异常：{}", e.getMessage());
            }
            return tickSec;
        });
        log.info("输血闭环已启用：启动后 {} 秒先推一轮，岗位池未就绪每 {} 秒追问，之后每 {} 分钟巡一次",
                first, pollSec, Math.max(1, cfg.getTickMinutes()));
    }
}
