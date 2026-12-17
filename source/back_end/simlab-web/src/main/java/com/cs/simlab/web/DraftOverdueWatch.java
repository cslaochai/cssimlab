package com.cs.simlab.web;

import com.cs.simlab.biz.config.BizSimProperties;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 超时催办办理的节拍器：每 N 分钟叫一次 {@link JourneyService#sweepDraftOverdue()}。
 *
 * <p>巡的是「医生名下还挂着的草稿超时待办」，动作是真实结诊/提交（病历日志、签名、待办闭环
 * 都由 HIS 落账）。观察台只读，不放手动办理按钮——积压该由仿真自己消化，不是演示时点一下。
 */
@Component
public class DraftOverdueWatch {

    private static final Logger log = LoggerFactory.getLogger(DraftOverdueWatch.class);

    private final JourneyService journey;
    private final BizSimProperties props;
    private final SimTickScheduler ticker;

    public DraftOverdueWatch(JourneyService journey, BizSimProperties props, SimTickScheduler ticker) {
        this.journey = journey;
        this.props = props;
        this.ticker = ticker;
    }

    @PostConstruct
    public void start() {
        BizSimProperties.Journey cfg = props.getJourney();
        if (!cfg.isDraftWatch()) {
            log.info("超时催办办理未启用（draft-watch=false）");
            return;
        }
        long minutes = Math.max(1, cfg.getDraftWatchMinutes());
        // 首次延后一轮再跑：进程刚起来时岗位池还没登录，先让门诊链路把 init 走完
        ticker.registerFixed("draft-overdue", minutes * 60, minutes * 60, () -> {
            try {
                journey.sweepDraftOverdue();
            } catch (Exception e) {
                log.debug("超时催办办理异常：{}", e.getMessage());
            }
        });
        log.info("超时催办办理已启用：每 {} 分钟扫一次名下草稿待办（单轮上限 {} 份）",
                minutes, cfg.getDraftWatchMaxPerSweep());
    }
}