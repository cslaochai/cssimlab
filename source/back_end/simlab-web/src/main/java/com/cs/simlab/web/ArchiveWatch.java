package com.cs.simlab.web;

import com.cs.simlab.biz.config.BizSimProperties;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 病案域节拍器：启动后先探岗位池，之后每 N 分钟叫一次 {@link JourneyService#archive()}。
 *
 * <p>病案室的归档核验、编码池、统计上报、急诊交班都不是业务流程自动产生的，
 * 没有这条节拍器，这几个页面打开永远是「待归档几千份、编码池一堆待编码、上报台账停在几个月前」。
 * 观察台只读，不暴露触发按钮；需要立刻看效果时手动调 POST /api/sim/archive/run 一轮。
 */
@Component
public class ArchiveWatch {

    private static final Logger log = LoggerFactory.getLogger(ArchiveWatch.class);

    /** 启动阶段最多追问岗位池多少次（12 × 20 秒 ≈ 4 分钟）。 */
    private static final int BOOT_POLLS = 12;

    private final JourneyService journey;
    private final BizSimProperties props;
    private final SimTickScheduler ticker;
    private volatile int bootPolled;

    public ArchiveWatch(JourneyService journey, BizSimProperties props, SimTickScheduler ticker) {
        this.journey = journey;
        this.props = props;
        this.ticker = ticker;
    }

    @PostConstruct
    public void start() {
        BizSimProperties.Archive cfg = props.getArchive();
        if (!cfg.isEnabled()) {
            log.info("病案域造数未启用（archive.enabled=false）");
            return;
        }
        if (!cfg.isAuto()) {
            log.info("病案域造数已启用但不自动跑（archive.auto=false）");
            return;
        }
        long first = Math.max(0, cfg.getFirstDelaySeconds());
        long tickSec = Math.max(1, cfg.getTickMinutes()) * 60L;
        long pollSec = Math.max(1, cfg.getPoolPollSeconds());
        ticker.registerAdaptive("archive", first, tickSec, () -> {
            try {
                if (!coderReady() && bootPolled < BOOT_POLLS) {
                    bootPolled++;
                    log.debug("病案域造数等岗位池就绪（第 {} 次追问）", bootPolled);
                    return pollSec;
                }
                bootPolled = 0;
                journey.archive();
            } catch (Exception e) {
                bootPolled = 0;
                log.debug("病案域造数巡检异常：{}", e.getMessage());
            }
            return tickSec;
        });
        log.info("病案域造数已启用：启动后 {} 秒先跑一轮，岗位池未就绪每 {} 秒追问，之后每 {} 分钟巡一次（每轮归档≤{} 份、编码≤{} 条）",
                first, pollSec, Math.max(1, cfg.getTickMinutes()),
                cfg.getArchivePerRound(), cfg.getCodeTaskPerRound());
    }

    /** 归档/编码要病案质控员，统计上报要统计上报员；缺任一岗位就等，不拿别的岗位顶。 */
    private boolean coderReady() {
        var pool = journey.pool();
        return pool != null && pool.has("coder") && pool.has("stat");
    }
}
