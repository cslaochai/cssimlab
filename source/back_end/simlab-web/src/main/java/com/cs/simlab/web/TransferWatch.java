package com.cs.simlab.web;

import com.cs.simlab.biz.config.BizSimProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 转科闭环的定时节拍：启动后先等岗位池登好，之后每 tickMinutes 跑一轮。
 *
 * <p>和会诊/体检的节拍器同一套路：不抢启动那一秒，岗位池没就绪就每隔 poolPollSeconds 探一次，
 * 就绪后转入固定周期——每天不停地「发起 → 等 → 转入科室接收/转出科室撤销」。
 */
@Component
public class TransferWatch {

    private static final Logger log = LoggerFactory.getLogger(TransferWatch.class);

    private final BizSimProperties props;
    private final JourneyService journey;
    private final TransferService service;
    private final SimTickScheduler ticker;
    private volatile boolean tickStarted = false;

    public TransferWatch(BizSimProperties props, JourneyService journey, TransferService service,
                         SimTickScheduler ticker) {
        this.props = props;
        this.journey = journey;
        this.service = service;
        this.ticker = ticker;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        BizSimProperties.Transfer cfg = props.getTransfer();
        if (!cfg.isAuto() || cfg.getTickMinutes() <= 0) {
            log.info("转科闭环节拍未开启（cs-sim.transfer.auto=false 或 tickMinutes<=0）");
            return;
        }
        long delay = Math.max(1, cfg.getFirstDelaySeconds());
        long tickSec = Math.max(1, cfg.getTickMinutes()) * 60L;
        ticker.registerAdaptive("transfer", delay, tickSec, () -> {
            BizSimProperties.Transfer c = props.getTransfer();
            if (!tickStarted) {
                try {
                    if (!poolReady()) {
                        journey.init(false);
                    }
                } catch (Exception e) {
                    log.warn("转科闭环探岗位池失败，稍后重试：{}", e.getMessage());
                    return Math.max(5, c.getPoolPollSeconds());
                }
                if (!poolReady()) {
                    return Math.max(5, c.getPoolPollSeconds());
                }
                tickStarted = true;
            }
            runOnce();
            return tickSec;
        });
        log.info("转科闭环节拍已注册：{} 秒后探岗位池，就绪后每 {} 分钟一轮", delay, cfg.getTickMinutes());
    }

    private boolean poolReady() {
        return journey.pool() != null && !journey.pool().snapshot().isEmpty();
    }

    private void runOnce() {
        try {
            Map<String, Object> r = service.sweep();
            log.info("转科闭环一轮：pending={} accepted={} cancelled={} applied={} failed={} today={}",
                    r.getOrDefault("pending", 0), r.getOrDefault("accepted", 0),
                    r.getOrDefault("cancelled", 0), r.getOrDefault("applied", 0),
                    r.getOrDefault("failed", 0), r.getOrDefault("today", ""));
        } catch (Exception e) {
            log.warn("转科闭环本轮异常：{}", e.getMessage());
        }
    }
}