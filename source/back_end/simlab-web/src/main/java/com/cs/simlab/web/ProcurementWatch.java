package com.cs.simlab.web;

import com.cs.simlab.biz.config.BizSimProperties;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 采购需求巡检的节拍器：每天一次（默认 00:30），把「该不该买」这件事扫一遍。
 *
 * <p>不是按张数造单：药品看全院可用量能不能撑到覆盖天数、远期批次够不够，
 * 耗材看在库量有没有掉到安全线，设备看有没有报废或长期停用。
 * 启动后先补跑当天这一轮（进程通常白天起，不补就整天看不到采购动作），
 * 之后每天只在这个时刻跑一次，一天不重复。
 */
@Component
public class ProcurementWatch {

    private static final Logger log = LoggerFactory.getLogger(ProcurementWatch.class);
    private static final LocalTime DEFAULT_AT = LocalTime.of(0, 30);

    private final JourneyService journey;
    private final BizSimProperties props;
    private final com.cs.simlab.persist.SimPersistService persist;

    private ScheduledExecutorService worker;
    /** 今天是否已经巡检过：跨进程重启也按自然日只跑一轮。 */
    private volatile LocalDate lastRunDate;
    /** 首轮补跑标记：启动后的第一次 tick 无论几点都跑（当天没跑过的话）。 */
    private volatile boolean firstTick = true;

    public ProcurementWatch(JourneyService journey, BizSimProperties props,
                            com.cs.simlab.persist.SimPersistService persist) {
        this.journey = journey;
        this.props = props;
        this.persist = persist;
    }

    @PostConstruct
    public void start() {
        BizSimProperties.Journey cfg = props.getJourney();
        if (!cfg.isProcurementWatch()) {
            log.info("采购需求巡检未启用（procurement-watch=false）");
            return;
        }
        LocalTime at = parseTime(cfg.getProcurementWatchAt());
        long delay = Math.max(1, cfg.getProcurementStartupDelayMinutes());

        worker = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "cs-sim-procurement-watch");
            t.setDaemon(true);
            return t;
        });
        worker.scheduleWithFixedDelay(() -> {
            try {
                tick(at);
            } catch (Exception e) {
                log.debug("采购需求巡检异常：{}", e.getMessage());
            }
        }, delay, 5, TimeUnit.MINUTES);
        log.info("采购需求巡检已启用：每天 {} 扫一次（启动 {} 分钟后先补跑当天这一轮）",
                at, delay);
    }

    private void tick(LocalTime at) {
        LocalDate today = LocalDate.now();
        // 进程重启会把内存里的「今天跑过」清掉，所以还要看一眼留痕：
        // 今天已经有巡检实例就不再补跑，免得每次热重启都多收一批货
        if (today.equals(lastRunDate) || today.equals(persist.lastInstanceDate("PROCUREMENT"))) {
            lastRunDate = today;
            firstTick = false;
            return;
        }
        boolean catchUp = firstTick;
        firstTick = false;
        if (!catchUp && LocalTime.now().isBefore(at)) {
            return;
        }
        journey.sweepProcurement();
        lastRunDate = today;
    }

    private static LocalTime parseTime(String text) {
        if (text == null || text.isBlank()) {
            return DEFAULT_AT;
        }
        try {
            return LocalTime.parse(text.trim());
        } catch (Exception e) {
            log.warn("procurement-watch-at 格式不对（{}），按 00:30 跑", text);
            return DEFAULT_AT;
        }
    }

    @PreDestroy
    public void stop() {
        if (worker != null) {
            worker.shutdownNow();
        }
    }
}