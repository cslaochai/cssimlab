package com.cs.simlab.web;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * 住院请假仿真节拍：应用就绪后注册到统一调度器，按固定间隔驱动
 * {@link InpatientLeaveSimService#sweep()}。HIS 暂不可达时由调度器保活，下一轮自动重试。
 *
 * <p>开关与节奏走配置（默认开启、45 秒一轮），配置前缀 {@code cs-sim.inpatient-leave}：
 * <pre>
 * cs-sim.inpatient-leave.enabled=false          # 关闭请假仿真
 * cs-sim.inpatient-leave.tick-seconds=45        # 巡检间隔
 * cs-sim.inpatient-leave.stay-min-minutes=15   # 正常外出时长下限
 * cs-sim.inpatient-leave.stay-max-minutes=60   # 正常外出时长上限
 * cs-sim.inpatient-leave.overdue-ratio=0.25    # 超期滞留样本比例（喂逾期催办）
 * cs-sim.inpatient-leave.max-active=3          # 同时在途（待审批/已批准/已离院）上限
 * cs-sim.inpatient-leave.new-interval-seconds=240  # 两次新建申请最小间隔
 * </pre>
 */
@Component
public class InpatientLeaveSimWatch {

    private static final Logger log = LoggerFactory.getLogger(InpatientLeaveSimWatch.class);

    private final InpatientLeaveSimService service;
    private final SimTickScheduler ticks;
    private final boolean enabled;
    private final long firstDelaySec;
    private final long tickSec;

    public InpatientLeaveSimWatch(InpatientLeaveSimService service,
                                  SimTickScheduler ticks,
                                  @Value("${cs-sim.inpatient-leave.enabled:true}") boolean enabled,
                                  @Value("${cs-sim.inpatient-leave.first-delay-seconds:20}") long firstDelaySec,
                                  @Value("${cs-sim.inpatient-leave.tick-seconds:45}") long tickSec) {
        this.service = service;
        this.ticks = ticks;
        this.enabled = enabled;
        this.firstDelaySec = Math.max(5, firstDelaySec);
        this.tickSec = Math.max(15, tickSec);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (!enabled) {
            log.info("住院请假仿真已关闭（sim.leave.enabled=false）");
            return;
        }
        ticks.registerAdaptive("inpatient-leave-sim", firstDelaySec, tickSec, () -> {
            try {
                service.sweep();
            } catch (Exception e) {
                // 单轮异常不能杀掉调度线程，下一轮继续
                log.warn("住院请假仿真本轮异常：{}", e.getMessage());
            }
            return tickSec;
        });
        log.info("住院请假仿真节拍已注册：{}s 后首轮，之后每 {}s 一轮", firstDelaySec, tickSec);
    }
}
