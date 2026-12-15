package com.cs.simlab.web;

import com.cs.simlab.biz.config.BizSimProperties;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 体检中心节拍器：启动 1 分钟后先跑一轮，之后每 N 分钟叫一次 {@link CheckupService#sweep()}。
 *
 * <p>体检单据是小时级的（登记、排队检查、医技出结果、总检、签发），
 * 但演示里要把一整天压进半小时，所以按 5 分钟一轮推一档。
 * 和其它链路的节拍器一样只在服务端推进，观察台只读。
 *
 * <p>首轮只等 1 分钟：以前等两轮（10 分钟），开发时频繁重启，进程活不到第一次扫描，
 * 体检单就整批停在已登记/检查中，看着像链路卡死。岗位池不够的话 sweep 会自己补建。
 */
@Component
public class CheckupWatch {

    private static final Logger log = LoggerFactory.getLogger(CheckupWatch.class);

    /** 首轮延后（分钟）：够门诊链路把岗位池建起来就行。 */
    private static final long FIRST_DELAY_MINUTES = 1;

    private final CheckupService checkupService;
    private final BizSimProperties props;

    private ScheduledExecutorService worker;

    public CheckupWatch(CheckupService checkupService, BizSimProperties props) {
        this.checkupService = checkupService;
        this.props = props;
    }

    @PostConstruct
    public void start() {
        BizSimProperties.Checkup cfg = props.getCheckup();
        if (!cfg.isEnabled()) {
            log.info("体检闭环未启用（checkup.enabled=false）");
            return;
        }
        if (!cfg.isAuto()) {
            log.info("体检闭环已启用但不自动跑（checkup.auto=false），只接受手动触发");
            return;
        }
        long minutes = Math.max(1, cfg.getTickMinutes());
        worker = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "cs-sim-checkup-watch");
            t.setDaemon(true);
            return t;
        });
        worker.scheduleWithFixedDelay(() -> {
            try {
                checkupService.sweep();
            } catch (Exception e) {
                log.debug("体检闭环巡检异常：{}", e.getMessage());
            }
        }, FIRST_DELAY_MINUTES, minutes, TimeUnit.MINUTES);
        log.info("体检闭环已启用：{} 分钟后先扫一轮，之后每 {} 分钟巡一次（每天最多登记 {} 位，收口最近 {} 天在办单，登记时段 {}:00-{}:00）",
                FIRST_DELAY_MINUTES, minutes, cfg.getMaxPerDay(), cfg.getBackfillDays(),
                cfg.getStartHour(), cfg.getEndHour());
    }

    @PreDestroy
    public void stop() {
        if (worker != null) {
            worker.shutdownNow();
        }
    }
}
