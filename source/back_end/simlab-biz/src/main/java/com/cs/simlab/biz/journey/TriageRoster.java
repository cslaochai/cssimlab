package com.cs.simlab.biz.journey;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 门诊分诊护士当班表：今天谁在门诊分诊，是护理排班排出来的，不是配置里写死一个人。
 *
 * <p>真实流程里，挂号员看的是「今天哪些医生出诊、哪些分诊护士当班」两块板：
 * 医生出诊决定号源（{@link OpdDayBoard} 从 /schedule/selectList 取），
 * 分诊护士当班决定签到/分诊用谁的账号（这里从 /nursing/schedule/weekMatrix 取门诊单元 unitType=2）。
 *
 * <p>取不到就当没这回事：沿用配置里的分诊护士，链路不受影响（HIS 重排班、护理部退回都会走到这里）。
 */
public final class TriageRoster {

    private static final Logger log = LoggerFactory.getLogger(TriageRoster.class);

    /** 门诊单元类型：与 NurseScheduleUnitTypeEnum 的「门诊」一致。 */
    private static final int UNIT_TYPE_OUTPATIENT = 2;

    /** 出勤态：上班（StaffDutyStatusEnum 1）。 */
    private static final int DUTY_ON = 1;

    /** 今天当班的一位分诊护士。 */
    public record Duty(long deptId, long employeeId, String nurseName) {
    }

    private final BizSimProperties props;
    private final JsonHttp http;

    public TriageRoster(BizSimProperties props, JsonHttp http) {
        this.props = props;
        this.http = http;
    }

    /**
     * 读今天每个门诊科室在岗的分诊护士。
     *
     * @param pool   岗位池：借各科护士长的账号读本科室的排班周矩阵（护理排班是 data_scope=3）
     * @param depts  今天开了门诊的科室（来自 HIS 花名册）
     * @param date   业务日
     */
    public Map<Long, Duty> load(RolePool pool, List<BizSimProperties.Journey.Dept> depts, LocalDate date) {
        Map<Long, Duty> out = new LinkedHashMap<>();
        if (pool == null || depts == null || depts.isEmpty() || date == null) {
            return out;
        }
        RoleSession admin = pool.one("admin");
        LocalDate monday = date.minusDays(date.getDayOfWeek().getValue() - 1L);
        Set<Long> seen = new LinkedHashSet<>();
        int miss = 0;
        for (BizSimProperties.Journey.Dept dept : depts) {
            if (dept == null || dept.getId() == null || dept.getId() <= 0 || !seen.add(dept.getId())) {
                continue;
            }
            long deptId = dept.getId();
            RoleSession reader = pool.headNurseFor(deptId);
            if (reader == null) {
                reader = admin;
            }
            if (reader == null) {
                miss++;
                continue;
            }
            ObjectNode q = http.mapper().createObjectNode();
            q.put("unitType", UNIT_TYPE_OUTPATIENT);
            q.put("wardId", deptId);
            q.put("weekStart", monday.toString());
            CallResult r = http.post("/nursing/schedule/weekMatrix", reader.token(), q.toString());
            if (r.bizCode() != 200) {
                miss++;
                continue;
            }
            Duty duty = pick(r.data().path("cells"), date);
            if (duty == null) {
                miss++;
                continue;
            }
            out.put(deptId, new Duty(deptId, duty.employeeId(), duty.nurseName()));
        }
        log.info("门诊分诊当班表 {}：{} 个科室查到当班护士，{} 个科室没有可用排班（沿用配置的分诊护士）",
                date, out.size(), miss);
        return out;
    }

    /** 在今天的格子里挑一个「已发布 + 上班」的护士；多个时按班次先后取第一个（早班先上）。 */
    private Duty pick(JsonNode cells, LocalDate date) {
        if (cells == null || !cells.isArray() || cells.isEmpty()) {
            return null;
        }
        String want = date.toString();
        List<Duty> hits = new ArrayList<>();
        for (JsonNode c : cells) {
            String day = c.path("scheduleDate").asText("");
            if (day.length() >= 10 && !want.equals(day.substring(0, 10))) {
                continue;
            }
            if (c.path("scheduleStatus").asInt(0) != DUTY_ON) {
                continue;
            }
            int publish = c.path("publishStatus").asInt(-1);
            if (publish != 2 && publish != 4) {
                // 草稿/待审核的排班不生效：按 PublishStatusEnum 只有已发布(2)/已变更(4)才算
                continue;
            }
            long emp = c.path("employeeId").asLong(0);
            if (emp <= 0) {
                continue;
            }
            hits.add(new Duty(0, emp, c.path("nurseName").asText("")));
        }
        return hits.isEmpty() ? null : hits.get(0);
    }
}
