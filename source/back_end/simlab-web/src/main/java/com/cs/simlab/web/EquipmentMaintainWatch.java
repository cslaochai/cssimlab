package com.cs.simlab.web;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.persist.SimPersistService;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalTime;

/**
 * 设备维保巡检的节拍器：每天一次（默认 07:30），设备科上班后把到期的机器排进保养。
 *
 * <p>为什么要有这一条：HIS 的「下次维保日期」= 最近维保日期 + 维保周期现算，
 * 没人登记保养的机器会一直逾期；靠改档案日期把红字抹掉是假数据，
 * 真实医院是设备科一台一台做出来的。启动后先补跑当天这一轮（进程通常白天起，
 * 不补就整天看不到保养动作），之后每天只在这个时刻跑一次。
 */
@Component
public class EquipmentMaintainWatch {

    private static final Logger log = LoggerFactory.getLogger(EquipmentMaintainWatch.class);
    private static final LocalTime DEFAULT_AT = LocalTime.of(7, 30);

    private final JourneyService journey;
    private final BizSimProperties props;
    private final SimPersistService persist;
    private final SimTickScheduler ticker;

    /** 今天是否已经巡检过：跨进程重启也按自然日只跑一轮。 */
    private volatile LocalDate lastRunDate;
    /** 首轮补跑标记：启动后的第一次 tick 无论几点都跑（当天没跑过的话）。 */
    private volatile boolean firstTick = true;

    public EquipmentMaintainWatch(JourneyService journey, BizSimProperties props,
                                  SimPersistService persist, SimTickScheduler ticker) {
        this.journey = journey;
        this.props = props;
        this.persist = persist;
        this.ticker = ticker;
    }

    @PostConstruct
    public void start() {
        BizSimProperties.Journey cfg = props.getJourney();
        if (!cfg.isMaintainWatch()) {
            log.info("设备维保巡检未启用（maintain-watch=false）");
            return;
        }
        LocalTime at = parseTime(cfg.getMaintainWatchAt());
        long delay = Math.max(1, cfg.getMaintainStartupDelayMinutes());

        ticker.registerFixed("maintain", delay * 60, 5 * 60, () -> {
            try {
                tick(at);
            } catch (Exception e) {
                log.debug("设备维保巡检异常：{}", e.getMessage());
            }
        });
        log.info("设备维保巡检已启用：每天 {} 扫一次（启动 {} 分钟后先补跑当天这一轮）", at, delay);
    }

    private void tick(LocalTime at) {
        LocalDate today = LocalDate.now();
        if (today.equals(lastRunDate) || today.equals(persist.lastInstanceDate("MAINTAIN"))) {
            lastRunDate = today;
            firstTick = false;
            return;
        }
        boolean catchUp = firstTick;
        firstTick = false;
        if (!catchUp && LocalTime.now().isBefore(at)) {
            return;
        }
        journey.sweepEquipmentMaintain();
        lastRunDate = today;
    }

    private static LocalTime parseTime(String text) {
        if (text == null || text.isBlank()) {
            return DEFAULT_AT;
        }
        try {
            return LocalTime.parse(text.trim());
        } catch (Exception e) {
            log.warn("maintain-watch-at 格式不对（{}），按 07:30 跑", text);
            return DEFAULT_AT;
        }
    }
}
