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
 * 药房库存水位巡检的节拍器：每 N 分钟叫一次 {@link JourneyService#sweepPharmacyStock()}。
 *
 * <p>巡的是「药房在架品种的可用量 vs 安全线」，动作是真实调拨单（建单→发出→接收），
 * 结果写留痕里的 PHARMACY_STOCK 实例。观察台只读，不放手动补货按钮——
 * 补货是仿真自己该做的动作，不是演示时点一下的按钮。
 */
@Component
public class PharmacyStockWatch {

    private static final Logger log = LoggerFactory.getLogger(PharmacyStockWatch.class);

    private final JourneyService journey;
    private final BizSimProperties props;

    private ScheduledExecutorService worker;

    public PharmacyStockWatch(JourneyService journey, BizSimProperties props) {
        this.journey = journey;
        this.props = props;
    }

    @PostConstruct
    public void start() {
        BizSimProperties.Journey cfg = props.getJourney();
        if (!cfg.isStockWatch()) {
            log.info("库存水位巡检未启用（stock-watch=false）");
            return;
        }
        long minutes = Math.max(1, cfg.getStockWatchMinutes());
        worker = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "cs-sim-stock-watch");
            t.setDaemon(true);
            return t;
        });
        // 首次延后一轮再跑：进程刚起来时岗位池还没登录，先让门诊链路把 init 走完
        worker.scheduleWithFixedDelay(() -> {
            try {
                journey.sweepPharmacyStock();
            } catch (Exception e) {
                log.debug("库存水位巡检异常：{}", e.getMessage());
            }
        }, minutes, minutes, TimeUnit.MINUTES);
        log.info("库存水位巡检已启用：每 {} 分钟扫一次药房安全线（安全线 {}，补到 {} 倍）",
                minutes, cfg.getStockSafeLine(), cfg.getStockTargetFactor());
    }

    @PreDestroy
    public void stop() {
        if (worker != null) {
            worker.shutdownNow();
        }
    }
}
