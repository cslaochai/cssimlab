package com.cs.simlab.web;

import com.cs.simlab.biz.config.BizSimProperties;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 出院随访 → 满意度评价闭环节拍器：启动后先探岗位池，之后每 N 分钟叫一次
 * {@link FollowupSurveyService#sweep()}。
 *
 * <p>观察台只读，不暴露手动触发按钮；随访与问卷推进都由节拍器按轮次自己消化。
 */
@Component
public class FollowupSurveyWatch {

    private static final Logger log = LoggerFactory.getLogger(FollowupSurveyWatch.class);

    /** 启动阶段最多追问岗位池多少次（12 × 20 秒 ≈ 4 分钟）。 */
    private static final int BOOT_POLLS = 12;

    private final FollowupSurveyService service;
    private final BizSimProperties props;
    private final SimTickScheduler ticker;
    private volatile int bootPolled;

    public FollowupSurveyWatch(FollowupSurveyService service, BizSimProperties props, SimTickScheduler ticker) {
        this.service = service;
        this.props = props;
        this.ticker = ticker;
    }

    @PostConstruct
    public void start() {
        BizSimProperties.FollowupSurvey cfg = props.getFollowupSurvey();
        if (!cfg.isEnabled()) {
            log.info("出院随访-满意度闭环未启用（followupSurvey.enabled=false）");
            return;
        }
        if (!cfg.isAuto()) {
            log.info("出院随访-满意度闭环已启用但不自动跑（followupSurvey.auto=false）");
            return;
        }
        long first = Math.max(0, cfg.getFirstDelaySeconds());
        long tickSec = Math.max(1, cfg.getTickMinutes()) * 60L;
        long pollSec = Math.max(1, cfg.getPoolPollSeconds());
        ticker.registerAdaptive("followup-survey", first, tickSec, () -> {
            try {
                if (!service.poolReady() && bootPolled < BOOT_POLLS) {
                    bootPolled++;
                    log.debug("出院随访-满意度闭环等岗位池就绪（第 {} 次追问）", bootPolled);
                    return pollSec;
                }
                bootPolled = 0;
                service.sweep();
            } catch (Exception e) {
                bootPolled = 0;
                log.debug("出院随访-满意度闭环巡检异常：{}", e.getMessage());
            }
            return tickSec;
        });
        log.info("出院随访-满意度闭环已启用：启动后 {} 秒先推一轮，岗位池未就绪每 {} 秒追问，之后每 {} 分钟巡一次（每轮随访≤{} 条、每天≤{} 条）",
                first, pollSec, Math.max(1, cfg.getTickMinutes()), cfg.getMaxFollowupPerRound(), cfg.getMaxFollowupPerDay());
    }
}