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
 * 普通会诊闭环节拍器：启动先探一轮，之后每 N 分钟叫一次 {@link ConsultService#sweep()}。
 *
 * <p>和营养科、住院、急诊几个节拍器一样，只在服务端推进；观察台只读，
 * 页面上不放开「接诊」「完成会诊」这类按钮——会诊动作由状态机按轮次自己消化。
 *
 * <p>首轮不再等整轮 tick：这个工程常态是「改一版、重启一次」，首轮延后太久，
 * 一晚上十几次重启就一次都轮不到会诊，HIS 侧那批单只能干等。
 * 现在的节奏是：起来 {@code first-delay-seconds} 先看岗位池，池子没登录完就按
 * {@code pool-poll-seconds} 追问，池子一好立刻推一轮，之后才回到 {@code tick-minutes}。
 */
@Component
public class ConsultWatch {

    private static final Logger log = LoggerFactory.getLogger(ConsultWatch.class);

    /** 启动阶段最多追问岗位池多少次（12 × 20 秒 ≈ 4 分钟，够四十多个账号登录）。 */
    private static final int BOOT_POLLS = 12;

    private final ConsultService consultService;
    private final BizSimProperties props;

    private volatile ScheduledExecutorService worker;
    /** 启动阶段已追问次数：追问超限就按常规节拍走，别 20 秒一次一直空转。 */
    private volatile int bootPolled;

    public ConsultWatch(ConsultService consultService, BizSimProperties props) {
        this.consultService = consultService;
        this.props = props;
    }

    @PostConstruct
    public void start() {
        BizSimProperties.Consult cfg = props.getConsult();
        if (!cfg.isEnabled()) {
            log.info("普通会诊闭环未启用（consult.enabled=false）");
            return;
        }
        if (!cfg.isAuto()) {
            log.info("普通会诊闭环已启用但不自动跑（consult.auto=false），只接受手动触发");
            return;
        }
        ScheduledExecutorService w = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "cs-sim-consult-watch");
            t.setDaemon(true);
            return t;
        });
        worker = w;
        long first = Math.max(0, cfg.getFirstDelaySeconds());
        w.schedule(this::tick, first, TimeUnit.SECONDS);
        log.info("普通会诊闭环已启用：启动后 {} 秒先推一轮，岗位池未就绪每 {} 秒追问，之后每 {} 分钟巡一次（单轮最多 {} 条）",
                first, Math.max(1, cfg.getPoolPollSeconds()), Math.max(1, cfg.getTickMinutes()), cfg.getMaxPerRound());
    }

    @PreDestroy
    public void stop() {
        ScheduledExecutorService w = worker;
        if (w != null) {
            w.shutdownNow();
        }
    }

    /** 一轮：岗位池没就绪就短暂追问，就绪了才推状态机，下一轮按常规节拍排。 */
    private void tick() {
        BizSimProperties.Consult cfg = props.getConsult();
        long next;
        try {
            if (!consultService.poolReady() && bootPolled < BOOT_POLLS) {
                bootPolled++;
                next = Math.max(1, cfg.getPoolPollSeconds());
                log.debug("普通会诊闭环等岗位池就绪（第 {} 次追问）", bootPolled);
            } else {
                bootPolled = 0;
                consultService.sweep();
                next = Math.max(1, cfg.getTickMinutes()) * 60L;
            }
        } catch (Exception e) {
            bootPolled = 0;
            log.debug("普通会诊闭环巡检异常：{}", e.getMessage());
            next = Math.max(1, cfg.getTickMinutes()) * 60L;
        }
        scheduleNext(next);
    }

    private void scheduleNext(long delaySeconds) {
        ScheduledExecutorService w = worker;
        if (w == null || w.isShutdown()) {
            return;
        }
        w.schedule(this::tick, Math.max(0, delaySeconds), TimeUnit.SECONDS);
    }
}
