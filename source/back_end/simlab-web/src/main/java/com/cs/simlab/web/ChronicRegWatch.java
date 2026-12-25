package com.cs.simlab.web;

import com.cs.simlab.biz.config.BizSimProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * 门诊慢特病备案的定时节拍：启动后等医保结算员岗位池就绪，之后每 tickMinutes 跑一轮。
 *
 * <p>不抢启动那一秒：岗位池没就绪就按 poolPollSeconds 探；就绪后按日配额滚动补量，
 * 每天少量几条，走 HIS 真实备案接口。
 */
@Component
public class ChronicRegWatch {

    private static final Logger log = LoggerFactory.getLogger(ChronicRegWatch.class);

    private final BizSimProperties props;
    private final JourneyService journey;
    private final ChronicRegService service;
    private final SimTickScheduler ticker;
    private volatile boolean poolReady = false;

    public ChronicRegWatch(BizSimProperties props, JourneyService journey, ChronicRegService service,
                           SimTickScheduler ticker) {
        this.props = props;
        this.journey = journey;
        this.service = service;
        this.ticker = ticker;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        BizSimProperties.ChronicReg cfg = props.getChronicReg();
        if (!cfg.isEnabled() || !cfg.isAuto()) {
            log.info("慢特病备案节拍未开启（enabled={} auto={}）", cfg.isEnabled(), cfg.isAuto());
            return;
        }
        long delay = Math.max(1, cfg.getFirstDelaySeconds());
        long tickSec = Math.max(1, cfg.getTickMinutes()) * 60L;
        ticker.registerAdaptive("chronic-reg", delay, Math.max(5, cfg.getPoolPollSeconds()), () -> {
            BizSimProperties.ChronicReg c = props.getChronicReg();
            if (!poolReady) {
                if (journey.pool() == null || journey.pool().all("insurance").isEmpty()) {
                    try {
                        journey.init(false);
                    } catch (Exception e) {
                        log.warn("慢特病备案探岗位池失败，稍后重试：{}", e.getMessage());
                        return Math.max(5, c.getPoolPollSeconds());
                    }
                }
                if (!service.poolReady()) {
                    return Math.max(5, c.getPoolPollSeconds());
                }
                poolReady = true;
            }
            try {
                var r = service.sweep();
                log.info("慢特病备案一轮：today={} total={} failed={}",
                        r.get("today"), ((java.util.Map<?, ?>) r.get("metrics")).get("createdTotal"),
                        ((java.util.Map<?, ?>) r.get("metrics")).get("failedTotal"));
            } catch (Exception e) {
                log.warn("慢特病备案本轮异常：{}", e.getMessage());
            }
            return tickSec;
        });
        log.info("慢特病备案节拍已注册：{} 秒后探岗位池，就绪后每 {} 分钟一轮，每天最多 {} 条",
                delay, cfg.getTickMinutes(), cfg.getMaxPerDay());
    }
}