package com.cs.simlab.biz.journey;

import com.cs.simlab.biz.auth.AuthClient;
import com.cs.simlab.biz.auth.Session;
import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 员工签到仿真（仿真侧打卡器）：代替员工在 HIS 里刷一下「上班到岗 / 下班签退」。
 *
 * <p>为什么放在仿真项目这边：HIS 界面不留打卡按钮——打卡是「人到岗」的物理动作，
 * 真实医院由考勤机或本人刷码产生。演示环境没有考勤机，就由仿真读当天已发布的上班排班，
 * 到点用<b>员工本人账号</b>调 HIS 的自助打卡接口（{@code /system/staffAttendance/myCheckIn|myCheckOut}），
 * 于是签到/签退、迟到早退判定、出勤台账的实到人数都是 HIS 真链路落的数据。
 *
 * <p>口径（用户定的：有排班记录就一定要到岗）：
 * <ul>
 *   <li>只处理「已发布 / 已变更」且 {@code duty_status=1（上班）} 的班次——休息、请假、培训、停班不打卡；</li>
 *   <li>签到窗口：班次开始前 {@code attendance-check-in-lead-minutes} 分钟起，到当天结束为止；
 *       班次已经过点的照打（记迟到），班已结束且 {@code attendance-backfill-missed=true} 时
 *       补一次「签到 + 立即签退」，把台账上的「未回填」清掉——有排班就该有人到，缺记录是仿真没跑，不是人没来；</li>
 *   <li>签退：已签到、未签退、到了班次结束时刻（夜班按次日算）；</li>
 *   <li>只给「排班日期=今天」的班补签到；昨天的夜班只补签退（补签昨天等于改写历史）；</li>
 *   <li>一轮限量 {@code attendance-watch-max-per-tick} 张：每个员工一次登录是这里最贵的一步，
 *       早班集中到岗时一轮打不完，下一轮接着打，不并发轰炸 HIS。</li>
 * </ul>
 */
public final class StaffAttendanceSim {

    private static final Logger log = LoggerFactory.getLogger(StaffAttendanceSim.class);

    private static final String CHECK_IN = "/system/staffAttendance/myCheckIn";
    private static final String CHECK_OUT = "/system/staffAttendance/myCheckOut";

    private final BizSimProperties props;
    private final JsonHttp http;
    private final AuthClient auth;
    private final HisDbDirectory hisDb;

    /** 员工账号 → 会话：一次登录反复打卡，别一张卡登一次（登录比打卡本身重得多）。 */
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();

    public StaffAttendanceSim(BizSimProperties props, JsonHttp http, AuthClient auth) {
        this.props = props;
        this.http = http;
        this.auth = auth;
        this.hisDb = HisDbDirectory.from(props);
    }

    /** 一轮的结果：给观察台/日志看的摘要。 */
    public record Report(int scanned, int due, int checkedIn, int checkedOut, int backfilled,
                         int skippedNoAccount, int failed, String note) {
    }

    public Report tick() {
        BizSimProperties.Journey cfg = props.getJourney();
        int lead = Math.max(0, cfg.getAttendanceCheckInLeadMinutes());
        int cap = Math.max(1, cfg.getAttendanceWatchMaxPerTick());
        boolean backfill = cfg.isAttendanceBackfillMissed();
        LocalDate today = LocalDate.now();
        LocalDateTime now = LocalDateTime.now();
        List<HisDbDirectory.AttendPlan> plans = hisDb == null
                ? List.of() : hisDb.attendancePlans(today);

        int due = 0;
        int checkedIn = 0;
        int checkedOut = 0;
        int backfilled = 0;
        int noAccount = 0;
        int failed = 0;
        for (HisDbDirectory.AttendPlan p : plans) {
            if (checkedIn + checkedOut + backfilled >= cap) {
                break;
            }
            if (!p.hasAccount()) {
                noAccount++;
                continue;
            }
            // 补签到只补「今天」的班：昨天夜班补签到等于把今天的到岗写成昨天，改写历史
            boolean todayPlan = today.equals(p.date());
            boolean wantIn = p.checkIn() == null && todayPlan
                    && !now.isBefore(p.startAt().minusMinutes(lead));
            // 签退对昨天跨零点的夜班也算：那段班今天早上才该走
            boolean wantOut = p.checkIn() != null && p.checkOut() == null && !now.isBefore(p.endAt());
            if (!wantIn && !wantOut) {
                continue;
            }
            due++;
            if (wantOut) {
                if (post(p, CHECK_OUT)) {
                    checkedOut++;
                } else {
                    failed++;
                }
                continue;
            }
            boolean late = now.isAfter(p.endAt());
            if (late && !backfill) {
                continue;
            }
            if (!post(p, CHECK_IN)) {
                failed++;
                continue;
            }
            if (late) {
                // 补卡：班已经过去了，签到后立刻补签退，别留一条「签到了但没签退」的悬空记录
                if (post(p, CHECK_OUT)) {
                    backfilled++;
                } else {
                    checkedIn++;
                    failed++;
                }
            } else {
                checkedIn++;
            }
        }

        String note = plans.isEmpty() ? "今天没有已发布的上班班次" : null;
        if (checkedIn + checkedOut + backfilled > 0 || failed > 0) {
            log.info("仿真打卡：应到 {} 条班，本轮 {} 张（签到 {} / 签退 {} / 补卡 {}），失败 {}，无账号 {}",
                    plans.size(), checkedIn + checkedOut + backfilled, checkedIn, checkedOut, backfilled,
                    failed, noAccount);
        }
        return new Report(plans.size(), due, checkedIn, checkedOut, backfilled, noAccount, failed, note);
    }

    /** 用该员工本人账号打一次卡；token 失效（401/403）重登一次再试。 */
    private boolean post(HisDbDirectory.AttendPlan plan, String path) {
        Session session = sessionOf(plan.userName());
        if (session == null) {
            return false;
        }
        CallResult r = http.post(path, session.token(), "{}");
        if (r.httpStatus() == 401 || r.httpStatus() == 403) {
            sessions.remove(plan.userName());
            Session again = sessionOf(plan.userName());
            if (again == null) {
                return false;
            }
            r = http.post(path, again.token(), "{}");
        }
        if (r.bizCode() != 200) {
            log.debug("仿真打卡未成功 {} {}：{} {}", plan.empName(), path, r.bizCode(), r.message());
            return false;
        }
        return true;
    }

    private Session sessionOf(String userName) {
        Session cached = sessions.get(userName);
        if (cached != null) {
            return cached;
        }
        try {
            Session session = auth.login(userName, props.getPassword());
            sessions.put(userName, session);
            return session;
        } catch (Exception e) {
            log.debug("仿真打卡登录失败 {}：{}", userName, e.getMessage());
            return null;
        }
    }
}
