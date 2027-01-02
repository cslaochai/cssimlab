package com.cs.simlab.web;

import com.cs.simlab.biz.config.BizSimProperties;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 员工打卡的节拍器：每 N 分钟叫一次 {@link JourneyService#sweepStaffAttendance()}。
 *
 * <p>盯的是「今天谁该上班、几点到、几点走」，动作是用员工本人账号调 HIS 自助打卡接口
 * （顶栏胶囊点的那一下）。演示环境没有考勤机，这一步由仿真代替员工完成；签到落库、迟到早退判定、
 * 出勤台账的实到人数都由 HIS 自己算，仿真只负责「人来了」这个事实。
 *
 * <p>观察台只读：不放开手动打卡按钮——否则演示时又变回「点一下才有人迟到」的人造数据。
 */
@Component
public class StaffAttendanceWatch {

    private static final Logger log = LoggerFactory.getLogger(StaffAttendanceWatch.class);

    private final JourneyService journey;
    private final BizSimProperties props;
    private final SimTickScheduler ticker;

    public StaffAttendanceWatch(JourneyService journey, BizSimProperties props, SimTickScheduler ticker) {
        this.journey = journey;
        this.props = props;
        this.ticker = ticker;
    }

    @PostConstruct
    public void start() {
        BizSimProperties.Journey cfg = props.getJourney();
        if (!cfg.isAttendanceWatch()) {
            log.info("员工签到仿真未启用（attendance-watch=false）");
            return;
        }
        long minutes = Math.max(1, cfg.getAttendanceWatchMinutes());
        // 首轮延后一轮：进程刚起来时岗位池与排班还在装配，先让门诊链路把 init 走完
        ticker.registerFixed("staff-attendance", minutes * 60, minutes * 60, () -> {
            try {
                journey.sweepStaffAttendance();
            } catch (Exception e) {
                log.debug("员工签到仿真异常：{}", e.getMessage());
            }
        });
        log.info("员工签到仿真已启用：每 {} 分钟按当天已发布上班班次打卡（提前 {} 分钟可签到，一轮上限 {} 张）",
                minutes, cfg.getAttendanceCheckInLeadMinutes(), cfg.getAttendanceWatchMaxPerTick());
    }
}
