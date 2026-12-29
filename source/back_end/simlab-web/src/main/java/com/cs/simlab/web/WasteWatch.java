package com.cs.simlab.web;

import com.cs.simlab.biz.config.BizSimProperties;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 医疗废物闭环节拍器：启动先探一轮，之后每 N 分钟叫一次 {@link WasteSimService#sweep()}。
 *
 * <p>与其它 Watch 同一套节奏：起来 {@code first-delay-seconds} 先看岗位池，池子没登录完就按
 * {@code pool-poll-seconds} 追问，池子一好立刻推一轮，之后才回到 {@code tick-minutes}。
 */
@Component
public class WasteWatch {

    private static final Logger log = LoggerFactory.getLogger(WasteWatch.class);

    /** 启动阶段最多追问岗位池多少次（10 × 20 秒 ≈ 3 分钟）。 */
    private static final int BOOT_POLLS = 10;

    private final WasteSimService wasteSim;
    private final BizSimProperties props;
    private final SimTickScheduler ticker;
    private volatile int bootPolled;

    public WasteWatch(WasteSimService wasteSim, BizSimProperties props, SimTickScheduler ticker) {
        this.wasteSim = wasteSim;
        this.props = props;
        this.ticker = ticker;
    }

    @PostConstruct
    public void start() {
        BizSimProperties.Waste cfg = props.getWaste();
        if (!cfg.isEnabled()) {
            log.info("医废闭环未启用（waste.enabled=false）");
            return;
        }
        if (!cfg.isAuto()) {
            log.info("医废闭环已启用但不自动跑（waste.auto=false），只接受手动触发");
            return;
        }
        long first = Math.max(0, cfg.getFirstDelaySeconds());
        long tickSec = Math.max(1, cfg.getTickMinutes()) * 60L;
        long pollSec = Math.max(1, cfg.getPoolPollSeconds());
        ticker.registerAdaptive("waste", first, tickSec, () -> {
            try {
                if (!wasteSim.poolReady() && bootPolled < BOOT_POLLS) {
                    bootPolled++;
                    log.debug("医废闭环等岗位池就绪（第 {} 次追问）", bootPolled);
                    return pollSec;
                }
                bootPolled = 0;
                wasteSim.sweep();
            } catch (Exception e) {
                bootPolled = 0;
                log.debug("医废闭环巡检异常：{}", e.getMessage());
            }
            return tickSec;
        });
        log.info("医废闭环已启用：启动后 {} 秒先推一轮，岗位池未就绪每 {} 秒追问，之后每 {} 分钟巡一次",
                first, pollSec, Math.max(1, cfg.getTickMinutes()));
    }
}
