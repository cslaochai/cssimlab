package com.cs.simlab.web;

import com.cs.simlab.device.engine.DevicePlatformEngine;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 绑定巡检员：每 10 秒看一次 HIS 当前在用的输液泵绑定，按设备编号做 diff；
 * 同时对账设备台账，HIS 里新增的档案补建运行时。
 *
 * <p>这样护士在 HIS 页面手工走完「申请—审批—发放」之后，仿真器不用等剧本调它，
 * 自己就会让新发的那台泵出数、把被换下的泵送进充电桩——页面点一下，床旁数据就跟着变。
 */
@Component
public class BindWatcher {

    private static final Logger log = LoggerFactory.getLogger(BindWatcher.class);

    private final JourneyService journey;
    private final DevicePlatformEngine devices;

    @Value("${cs-sim.bind-watch:true}")
    private boolean enabled;

    private ScheduledExecutorService worker;

    public BindWatcher(JourneyService journey, DevicePlatformEngine devices) {
        this.journey = journey;
        this.devices = devices;
    }

    @PostConstruct
    public void start() {
        if (!enabled || !devices.isProducer()) {
            log.info("绑定巡检未启用（bind-watch={}，设备侧 producer={}）", enabled, devices.isProducer());
            return;
        }
        worker = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "cs-sim-bind-watch");
            t.setDaemon(true);
            return t;
        });
        worker.scheduleWithFixedDelay(() -> {
            try {
                journey.syncBindings();
                devices.syncRoster();
            } catch (Exception e) {
                log.debug("绑定巡检异常：{}", e.getMessage());
            }
        }, 8, 10, TimeUnit.SECONDS);
        log.info("绑定巡检已启用：每 10 秒对比一次 HIS 在用绑定与设备台账");
    }

    @PreDestroy
    public void stop() {
        if (worker != null) {
            worker.shutdownNow();
        }
    }
}
