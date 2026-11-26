package com.cs.simlab.biz.journey;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.List;

/**
 * 号源种子：当天没有可挂的号时，按配置的科室/医生/诊室补一条排班并走完「提交→审核发布」。
 *
 * <p>为什么必须做这一步：HIS 的排班是人事行为，测试库往往只有上周或下周的排班，
 * 「今天」通常一条都没有。没有今天的号源，后面的挂号、签到、接诊整条链路全断，
 * 而且断得毫无提示——表现是「造数机空转」。所以造数机得自己把今天的门诊开起来。
 */
public final class ScheduleSeeder {

    private static final Logger log = LoggerFactory.getLogger(ScheduleSeeder.class);

    private final BizSimProperties props;
    private final JsonHttp http;

    public ScheduleSeeder(BizSimProperties props, JsonHttp http) {
        this.props = props;
        this.http = http;
    }

    /** 号源打满时按「加号」补能：加号走的就是 HIS 的加号接口，号段余量同步摊开并留痕。 */
    public synchronized boolean topUpSource(RoleSession scheduler, LocalDate date) {
        List<BizSimProperties.Journey.Clinic> clinics = props.getJourney().getClinics();
        if (clinics.isEmpty()) {
            clinics = List.of(singleClinic(props.getJourney()));
        }
        int added = 0;
        for (BizSimProperties.Journey.Clinic c : clinics) {
            long id = findScheduleId(scheduler, date, c.getDoctorId());
            if (id <= 0) {
                continue;
            }
            // 单次加号上限 50（HIS 校验），补能按上限加，多补几次没有副作用
            int num = c.getTotalSource() == null || c.getTotalSource() <= 0 ? 50 : Math.min(50, c.getTotalSource());
            ObjectNode body = http.mapper().createObjectNode();
            body.put("scheduleId", id);
            body.put("addNum", num);
            body.put("reason", "仿真补号");
            CallResult r = http.post("/schedule/addSource", scheduler.token(), body.toString());
            if (r.bizCode() == 200) {
                added += num;
            } else {
                log.warn("加号失败 {}：{} {}", c.getDoctorName(), r.bizCode(), r.message());
            }
        }
        if (added > 0) {
            log.info("当日号源已用满，按加号补入 {} 个号源", added);
        }
        return added > 0;
    }

    /** 幂等：已有当天同医生的排班就复用，不会重复写库。 */
    public synchronized void ensureTodaySchedule(RoleSession scheduler, RoleSession outpatient, LocalDate date) {
        BizSimProperties.Journey cfg = props.getJourney();
        List<BizSimProperties.Journey.Clinic> clinics = cfg.getClinics();
        if (clinics.isEmpty()) {
            clinics = List.of(singleClinic(cfg));
        }
        int opened = 0;
        for (BizSimProperties.Journey.Clinic c : clinics) {
            if (seedOne(scheduler, outpatient, date, c)) {
                opened++;
            }
        }
        log.info("当天开诊医生 {} 位（共 {} 位）", opened, clinics.size());
    }

    private BizSimProperties.Journey.Clinic singleClinic(BizSimProperties.Journey cfg) {
        BizSimProperties.Journey.Clinic c = new BizSimProperties.Journey.Clinic();
        c.setDoctorId(cfg.getDoctorId());
        c.setDoctorName(cfg.getDoctorName());
        c.setRoomId(cfg.getRoomId());
        c.setRoomName(cfg.getRoomName());
        c.setTotalSource(cfg.getTotalSource());
        return c;
    }

    private boolean seedOne(RoleSession scheduler, RoleSession outpatient, LocalDate date,
                            BizSimProperties.Journey.Clinic c) {
        BizSimProperties.Journey cfg = props.getJourney();
        long existing = findScheduleId(scheduler, date, c.getDoctorId());
        if (existing > 0) {
            submitAndPublish(scheduler, outpatient, existing);
            return true;
        }
        ObjectNode body = http.mapper().createObjectNode();
        body.put("deptId", cfg.getDeptId());
        body.put("deptName", cfg.getDeptName());
        body.put("doctorId", c.getDoctorId());
        body.put("doctorName", c.getDoctorName());
        body.put("staffType", 1);
        body.put("scheduleDate", date.toString());
        // 开始/结束时间在 DTO 上是 @NotBlank，校验发生在 applyShift 之前，
        // 所以即使传了 shiftId 也必须显式带上一组时间，否则直接 400
        body.put("startTime", "08:00");
        body.put("endTime", "17:00");
        body.put("shiftId", cfg.getShiftId());
        body.put("totalSource", c.getTotalSource());
        body.put("registFee", cfg.getRegistFee());
        body.put("diagnosisFee", cfg.getDiagnosisFee());
        body.put("diagnosisTier", 1);
        body.put("isExpert", 0);
        body.put("expertFee", "0.00");
        body.put("isAppointment", 1);
        body.put("appointmentSource", c.getTotalSource());
        body.put("roomId", c.getRoomId());
        body.put("roomName", c.getRoomName());
        body.put("status", 1);

        CallResult created = http.post("/schedule/scheduleUpsert", scheduler.token(), body.toString());
        if (created.bizCode() != 200) {
            log.warn("补排班失败 {}：{} {}", c.getDoctorName(), created.bizCode(), created.message());
            return false;
        }
        long id = findScheduleId(scheduler, date, c.getDoctorId());
        if (id <= 0) {
            log.warn("补排班成功但没查到排班 ID：{}", c.getDoctorName());
            return false;
        }
        submitAndPublish(scheduler, outpatient, id);
        log.info("已补当天排班：{}（{}，{} 个号）", c.getDoctorName(), c.getRoomName(), c.getTotalSource());
        return true;
    }

    private void submitAndPublish(RoleSession scheduler, RoleSession outpatient, long scheduleId) {
        CallResult submit = http.post("/schedule/submit?scheduleId=" + scheduleId, scheduler.token(), "{}");
        if (submit.bizCode() != 200) {
            // 已经是待审核/已发布时提交会拒，这不是错误
            log.debug("提交排班 {}：{} {}", scheduleId, submit.bizCode(), submit.message());
        }
        RoleSession auditor = outpatient != null ? outpatient : scheduler;
        CallResult publish = http.post("/schedule/auditPublish?scheduleIds=" + scheduleId, auditor.token(), "{}");
        if (publish.bizCode() != 200) {
            log.warn("审核发布排班 {} 失败：{} {}", scheduleId, publish.bizCode(), publish.message());
        }
    }

    private long findScheduleId(RoleSession reader, LocalDate date, long doctorId) {
        BizSimProperties.Journey cfg = props.getJourney();
        ObjectNode q = http.mapper().createObjectNode();
        q.put("deptId", cfg.getDeptId());
        q.put("startDate", date.toString());
        q.put("endDate", date.toString());
        if (doctorId > 0) {
            q.put("doctorId", doctorId);
        }
        CallResult r = http.post("/schedule/list", reader.token(), q.toString());
        if (r.bizCode() != 200) {
            log.warn("查当天排班失败：{} {}", r.bizCode(), r.message());
            return -1;
        }
        long maxId = -1;
        for (JsonNode n : r.data()) {
            long id = n.path("id").asLong();
            long doc = n.path("doctorId").asLong();
            if (doctorId > 0 ? doc == doctorId : doc == cfg.getDoctorId()) {
                if (id > maxId) {
                    maxId = id;
                }
            }
        }
        return maxId;
    }
}
