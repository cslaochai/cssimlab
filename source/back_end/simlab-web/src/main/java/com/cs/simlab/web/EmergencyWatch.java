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
 * 急诊动线的节拍器：每 {@code tick-seconds} 叫一次 {@link EmergencyService#sweep()}。
 *
 * <p>登记、候诊、复评、接诊、结局都由状态机按轮次自行消化，观察台只读——
 * 不在页面上放「接诊 / 转留观 / 办离院」按钮，点了就变成人工操作，不是仿真。
 */
@Component
public class EmergencyWatch {

    private static final Logger log = LoggerFactory.getLogger(EmergencyWatch.class);

    private final EmergencyService emergencyService;
    private final BizSimProperties props;

    private ScheduledExecutorService worker;

    public EmergencyWatch(EmergencyService emergencyService, BizSimProperties props) {
        this.emergencyService = emergencyService;
        this.props = props;
    }

    @PostConstruct
    public void start() {
        BizSimProperties.Emergency cfg = props.getEmergency();
        if (!cfg.isEnabled() || !cfg.isAuto()) {
            log.info("急诊动线未启用自动巡检（emergency.enabled/auto=false）");
            return;
        }
        int tick = Math.max(10, cfg.getTickSeconds());
        worker = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "cs-sim-emergency");
            t.setDaemon(true);
            return t;
        });
        // 首次延后两轮：进程刚起来岗位池还没登录，先让门诊链路把 init 走完
        worker.scheduleWithFixedDelay(() -> {
            try {
                emergencyService.sweep();
            } catch (Exception e) {
                log.debug("急诊动线巡检异常：{}", e.getMessage());
            }
        }, tick * 2L, tick, TimeUnit.SECONDS);
        log.info("急诊动线已启用：每 {} 秒巡一次（在诊上限 {}，候诊 {} 秒 / 诊治 {} 秒 / 留观 {} 分钟）",
                tick, cfg.getMaxInFlight(), cfg.getWaitSeconds(), cfg.getTreatSeconds(), cfg.getObserveMinutes());
        log.info("留观兜底巡查：留观超 {} 分钟开始收尾、超 {} 分钟强制给结论；启动首轮全量扫，之后每轮最多 {} 条",
                cfg.getObserveOverdueMinutes(), cfg.getObserveHardStopMinutes(), cfg.getOverdueSweepPerRound());
    }

    @PreDestroy
    public void stop() {
        if (worker != null) {
            worker.shutdownNow();
        }
    }
}