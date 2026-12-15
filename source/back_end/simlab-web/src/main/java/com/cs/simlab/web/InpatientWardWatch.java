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
 * 住院在院状态机的节拍器：每 N 分钟叫一次 {@link InpatientWardService#sweep()}。
 *
 * <p>每轮先回读 HIS 住院列表对账，再按阶段推进在院仿真患者；观察台只读，不放手动出院/开嘱按钮——
 * 在院过程由状态机按轮次自行消化，不是演示时点一下。
 */
@Component
public class InpatientWardWatch {

    private static final Logger log = LoggerFactory.getLogger(InpatientWardWatch.class);

    private final InpatientWardService wardService;
    private final BizSimProperties props;

    private ScheduledExecutorService worker;
    private ScheduledExecutorService chargeWorker;

    public InpatientWardWatch(InpatientWardService wardService, BizSimProperties props) {
        this.wardService = wardService;
        this.props = props;
    }

    @PostConstruct
    public void start() {
        BizSimProperties.InpatientWard cfg = props.getInpatientWard();
        if (!cfg.isEnabled()) {
            log.info("住院在院状态机未启用（inpatient-ward.enabled=false）");
            return;
        }
        long minutes = Math.max(1, cfg.getWatchMinutes());
        worker = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "cs-sim-ward-watch");
            t.setDaemon(true);
            return t;
        });
        // 首次延后一轮再跑：进程刚起来岗位池还没登录，先让门诊链路把 init 走完。
        worker.scheduleWithFixedDelay(() -> {
            try {
                wardService.sweep();
            } catch (Exception e) {
                log.debug("住院状态机巡检异常：{}", e.getMessage());
            }
        }, minutes, minutes, TimeUnit.MINUTES);
        log.info("住院在院状态机已启用：每 {} 分钟巡一次在院患者（在院上限 {}，满 {} 小时可出院）",
                minutes, cfg.getMaxInWard(), cfg.getDischargeAfterHours());

        // 床日费用节拍：比状态机快得多——住院收入是按天滚的，不跟出院节奏走。
        if (cfg.isDailyChargeEnabled()) {
            long seconds = Math.max(20, cfg.getDailyChargeIntervalSeconds());
            int limit = Math.max(1, cfg.getDailyChargeLimit());
            chargeWorker = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "cs-sim-ward-daily-charge");
                t.setDaemon(true);
                return t;
            });
            chargeWorker.scheduleWithFixedDelay(() -> {
                try {
                    wardService.chargeDaily(limit);
                } catch (Exception e) {
                    log.debug("床日批量计费异常：{}", e.getMessage());
                }
            }, seconds, seconds, TimeUnit.SECONDS);
            log.info("住院床日批量计费已启用：每 {} 秒给最多 {} 位在院患者补当天费用", seconds, limit);
        }
    }

    @PreDestroy
    public void stop() {
        if (worker != null) {
            worker.shutdownNow();
        }
        if (chargeWorker != null) {
            chargeWorker.shutdownNow();
        }
    }
}
