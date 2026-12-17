package com.cs.simlab.web;

import com.cs.simlab.biz.config.BizSimProperties;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 设备告警处理的节拍器：每 N 秒叫一次 {@link JourneyService#sweepDeviceAlarms()}。
 *
 * <p>巡的是 HIS 设备告警中心里待处理（handledFlag=0）的告警，动作用池内设备科岗位账号真实调
 * /iot/event/handle 接口，处理人由 HIS 按登录人落账。观察台只读，不暴露手动办理按钮。
 */
@Component
public class DeviceAlarmWatch {

    private static final Logger log = LoggerFactory.getLogger(DeviceAlarmWatch.class);

    private final JourneyService journey;
    private final BizSimProperties props;
    private final SimTickScheduler ticker;

    public DeviceAlarmWatch(JourneyService journey, BizSimProperties props, SimTickScheduler ticker) {
        this.journey = journey;
        this.props = props;
        this.ticker = ticker;
    }

    @PostConstruct
    public void start() {
        BizSimProperties.Journey cfg = props.getJourney();
        if (!cfg.isDeviceAlarmWatch()) {
            log.info("设备告警处理未启用（device-alarm-watch=false）");
            return;
        }
        long seconds = Math.max(5, cfg.getDeviceAlarmWatchSeconds());
        ticker.registerFixed("device-alarm", seconds, seconds, () -> {
            try {
                journey.sweepDeviceAlarms();
            } catch (Exception e) {
                log.debug("设备告警处理异常：{}", e.getMessage());
            }
        });
        log.info("设备告警处理已启用：每 {} 秒扫一次待处理设备告警（单轮上限 {} 条）",
                seconds, cfg.getDeviceAlarmWatchMaxPerSweep());
    }
}