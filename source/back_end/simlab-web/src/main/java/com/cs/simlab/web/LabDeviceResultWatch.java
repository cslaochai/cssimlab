package com.cs.simlab.web;

import com.cs.simlab.biz.config.BizSimProperties;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 检验设备结果仿真节拍器：定时扫描已签收检验单并通过 MQTT 回传 HIS。
 */
@Component
public class LabDeviceResultWatch {

    private static final Logger log = LoggerFactory.getLogger(LabDeviceResultWatch.class);

    private final LabDeviceResultService service;
    private final BizSimProperties props;
    private final SimTickScheduler ticker;

    public LabDeviceResultWatch(LabDeviceResultService service,
                               BizSimProperties props,
                               SimTickScheduler ticker) {
        this.service = service;
        this.props = props;
        this.ticker = ticker;
    }

    @PostConstruct
    public void start() {
        BizSimProperties.LabSim cfg = props.getLabSim();
        if (cfg == null || !cfg.isEnabled()) {
            log.info("[lab-device] 检验设备结果仿真未启用");
            return;
        }
        long interval = Math.max(10, cfg.getPollIntervalSeconds());
        long initialDelay = Math.max(5, cfg.getInitialDelaySeconds());
        ticker.registerFixed("lab-device-result", initialDelay, interval, () -> {
            try {
                service.sweep();
            } catch (Exception e) {
                log.warn("[lab-device] 检验设备结果扫描异常：{}", e.getMessage());
            }
        });
        log.info("[lab-device] 已启用：{} 秒后开始，每 {} 秒扫描一次，topic={}",
                initialDelay, interval, cfg.getMqResultTopic());
    }
}
