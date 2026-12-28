package com.cs.simlab.web;

import com.cs.simlab.biz.config.BizSimProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 检查预约仿真的定时节拍：启动后等 HIS 就绪，之后每 tickSeconds 跑一轮「签到今日到点单 + 补占号」。
 *
 * <p>一轮只推进一小步：占号批量和签到批量都按配置收口，避免一次性把几千张申请砸进号源表。
 */
@Component
public class ExamAppointSimWatch {

    private static final Logger log = LoggerFactory.getLogger(ExamAppointSimWatch.class);

    private final ExamAppointSimService service;
    private final SimTickScheduler ticker;
    private final boolean enabled;
    private final boolean auto;
    private final int tickSeconds;
    private final int firstDelaySeconds;

    public ExamAppointSimWatch(ExamAppointSimService service, SimTickScheduler ticker,
                               @Value("${cs-sim.exam-appoint.enabled:true}") boolean enabled,
                               @Value("${cs-sim.exam-appoint.auto:true}") boolean auto,
                               @Value("${cs-sim.exam-appoint.tick-seconds:120}") int tickSeconds,
                               @Value("${cs-sim.exam-appoint.first-delay-seconds:30}") int firstDelaySeconds) {
        this.service = service;
        this.ticker = ticker;
        this.enabled = enabled;
        this.auto = auto;
        this.tickSeconds = Math.max(15, tickSeconds);
        this.firstDelaySeconds = Math.max(5, firstDelaySeconds);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (!enabled || !auto) {
            log.info("检查预约仿真节拍未开启（enabled={} auto={}）", enabled, auto);
            return;
        }
        ticker.registerAdaptive("exam-appoint", firstDelaySeconds, tickSeconds, () -> {
            try {
                Map<String, Object> r = service.sweep();
                Object booked = r.get("booked");
                Object arrived = r.get("arrived");
                if ((booked instanceof Integer b && b > 0) || (arrived instanceof Integer a && a > 0)) {
                    log.info("检查预约仿真一轮：新占号 {} 张、到检签到 {} 张", booked, arrived);
                }
            } catch (Exception e) {
                log.warn("检查预约仿真本轮异常：{}", e.getMessage());
            }
            return (long) tickSeconds;
        });
        log.info("检查预约仿真节拍已注册：{} 秒后首轮，之后每 {} 秒一轮", firstDelaySeconds, tickSeconds);
    }
}
