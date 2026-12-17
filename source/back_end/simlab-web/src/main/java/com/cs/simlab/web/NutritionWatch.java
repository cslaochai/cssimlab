package com.cs.simlab.web;

import com.cs.simlab.biz.config.BizSimProperties;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 营养科链路的节拍器：每 N 分钟叫一次 {@link NutritionService#sweep()}。
 *
 * <p>和住院、急诊、手术室几个节拍器一样，只在服务端推进；观察台只读，
 * 页面上不放开「登记筛查」「确认配餐」这类按钮——营养科的动作由状态机按轮次自己消化。
 */
@Component
public class NutritionWatch {

    private static final Logger log = LoggerFactory.getLogger(NutritionWatch.class);

    private final NutritionService nutritionService;
    private final BizSimProperties props;
    private final SimTickScheduler ticker;

    public NutritionWatch(NutritionService nutritionService, BizSimProperties props, SimTickScheduler ticker) {
        this.nutritionService = nutritionService;
        this.props = props;
        this.ticker = ticker;
    }

    @PostConstruct
    public void start() {
        BizSimProperties.Nutrition cfg = props.getNutrition();
        if (!cfg.isEnabled()) {
            log.info("营养科链路未启用（nutrition.enabled=false）");
            return;
        }
        if (!cfg.isAuto()) {
            log.info("营养科链路已启用但不自动跑（nutrition.auto=false），只接受手动触发");
            return;
        }
        long minutes = Math.max(1, cfg.getTickMinutes());
        // 首轮延后两轮：入院要先把人收进病房，营养科才有患者可筛。
        ticker.registerFixed("nutrition", minutes * 2 * 60, minutes * 60, () -> {
            try {
                nutritionService.sweep();
            } catch (Exception e) {
                log.debug("营养科链路巡检异常：{}", e.getMessage());
            }
        });
        log.info("营养科链路已启用：每 {} 分钟巡一次（营养科 {}，每轮最多 {} 位患者）",
                minutes, cfg.getNutritionDeptId(), cfg.getMaxPatientsPerRound());
    }
}