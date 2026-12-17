package com.cs.simlab.web;

import com.cs.simlab.biz.config.BizSimProperties;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 日间手术链路的节拍器：启动先探一轮，之后每 N 分钟叫一次 {@link DaySurgeryService#sweep()}。
 *
 * <p>和营养科、会诊、住院等节拍器一样，只在 Java 仿真服务端循环推进；观察台只读，
 * 页面上不放开「评估」「安排」「完成」「离院」这类按钮——动作由状态机用真实岗位账号
 * 按轮次调 HIS 接口自己消化。
 */
@Component
public class DaySurgeryWatch {

    private static final Logger log = LoggerFactory.getLogger(DaySurgeryWatch.class);

    /** 启动阶段最多追问岗位池多少次（12 × 20 秒 ≈ 4 分钟）。 */
    private static final int BOOT_POLLS = 12;

    private final DaySurgeryService daySurgeryService;
    private final BizSimProperties props;
    private final SimTickScheduler ticker;
    private volatile int bootPolled;

    public DaySurgeryWatch(DaySurgeryService daySurgeryService, BizSimProperties props, SimTickScheduler ticker) {
        this.daySurgeryService = daySurgeryService;
        this.props = props;
        this.ticker = ticker;
    }

    @PostConstruct
    public void start() {
        BizSimProperties.DaySurgery cfg = props.getDaySurgery();
        if (!cfg.isEnabled()) {
            log.info("日间手术链路未启用（day-surgery.enabled=false）");
            return;
        }
        if (!cfg.isAuto()) {
            log.info("日间手术链路已启用但不自动跑（day-surgery.auto=false），只接受手动触发");
            return;
        }
        long first = Math.max(0, cfg.getFirstDelaySeconds());
        long tickSec = Math.max(1, cfg.getTickMinutes()) * 60L;
        ticker.registerFixed("daySurgery", first, tickSec, () -> {
            try {
                daySurgeryService.sweep();
            } catch (Exception e) {
                log.debug("日间手术链路巡检异常：{}", e.getMessage());
            }
        });
        log.info("日间手术链路已启用：启动后 {} 秒先推一轮，之后每 {} 分钟巡一次（科室 {}，每科每天最多新开 {} 张）",
                first, Math.max(1, cfg.getTickMinutes()), cfg.getDeptIds(), cfg.getMaxNewPerDay());
    }
}