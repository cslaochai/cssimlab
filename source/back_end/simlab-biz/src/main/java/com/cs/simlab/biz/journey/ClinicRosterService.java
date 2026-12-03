package com.cs.simlab.biz.journey;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 门诊出诊花名册：启动时从 HIS 真实岗位/账号/诊室目录拉取，替代 yml 里手维护的平行矩阵。
 *
 * <p>拉不到（HIS 未启动、端点 401/500）时退回 yml 兜底配置，保证仿真器在离线演示场景仍能跑。
 */
public final class ClinicRosterService {

    private static final Logger log = LoggerFactory.getLogger(ClinicRosterService.class);

    /** 不做门诊排班的科室：重症医学科(ICU)，沿用台账生成脚本的排除口径。 */
    private static final Set<Long> EXCLUDE_DEPT_IDS = Set.of(19580050L);

    private final BizSimProperties props;
    private final JsonHttp http;

    public ClinicRosterService(BizSimProperties props, JsonHttp http) {
        this.props = props;
        this.http = http;
    }

    /**
     * 解析出诊科室矩阵。
     *
     * @param adminToken 已登录的管理员 token；为空则直接走 yml 兜底
     */
    public List<BizSimProperties.Journey.Dept> resolve(String adminToken) {
        if (adminToken != null && !adminToken.isBlank()) {
            try {
                List<BizSimProperties.Journey.Dept> roster = fetch(adminToken);
                if (!roster.isEmpty()) {
                    // 花名册只带分诊护士：排班员是岗位授权，不在花名册字段里，按科室从 yml 补齐
                    mergeSchedulerUsers(roster);
                    log.info("已从 HIS 拉取出诊花名册：{} 个科室", roster.size());
                    return roster;
                }
            } catch (Exception e) {
                log.warn("拉取 HIS 出诊花名册失败，退回 yml 兜底：{}", e.getMessage());
            }
        }
        List<BizSimProperties.Journey.Dept> fallback = props.getJourney().getDepts();
        return fallback == null ? new ArrayList<>() : fallback;
    }

    /**
     * 把 yml 矩阵里的排班员账号按科室贴回花名册。
     *
     * <p>HIS 的 simClinicRoster 只返回分诊护士，没有排班员字段——排班员是「岗位」不是花名册属性。
     * 不补这一步，RolePool 里就只剩 accounts 里那一个排班员，开班又会退回跨科被拒的老路。
     */
    private void mergeSchedulerUsers(List<BizSimProperties.Journey.Dept> roster) {
        Map<Long, String> fromYml = new LinkedHashMap<>();
        for (BizSimProperties.Journey.Dept d : props.getJourney().getDepts()) {
            if (d.getId() != null && d.getSchedulerUsername() != null && !d.getSchedulerUsername().isBlank()) {
                fromYml.put(d.getId(), d.getSchedulerUsername());
            }
        }
        int merged = 0;
        for (BizSimProperties.Journey.Dept d : roster) {
            if (d.getSchedulerUsername() == null || d.getSchedulerUsername().isBlank()) {
                String user = fromYml.get(d.getId());
                if (user != null) {
                    d.setSchedulerUsername(user);
                    merged++;
                }
            }
        }
        log.info("按科室补齐排班员账号：{} 个", merged);
    }

    private List<BizSimProperties.Journey.Dept> fetch(String token) {
        CallResult r = http.get("/system/employee/simClinicRoster", token);
        if (r.bizCode() != 200 || r.data() == null || !r.data().isArray()) {
            log.warn("花名册接口未返回数据：code={} {}", r.bizCode(), r.message());
            return List.of();
        }
        Map<Long, BizSimProperties.Journey.Dept> byDept = new LinkedHashMap<>();
        for (JsonNode n : r.data()) {
            long deptId = n.path("deptId").asLong(0);
            if (deptId <= 0 || EXCLUDE_DEPT_IDS.contains(deptId)) {
                continue;
            }
            BizSimProperties.Journey.Dept dept = byDept.computeIfAbsent(deptId, k -> {
                BizSimProperties.Journey.Dept d = new BizSimProperties.Journey.Dept();
                d.setId(deptId);
                d.setName(n.path("deptName").asText(""));
                d.setTriageUsername(n.path("triageUsername").asText(""));
                return d;
            });
            // 同一科室首行未带分诊账号时，后续行补上
            String triage = n.path("triageUsername").asText("");
            if ((dept.getTriageUsername() == null || dept.getTriageUsername().isBlank()) && !triage.isBlank()) {
                dept.setTriageUsername(triage);
            }
            BizSimProperties.Journey.Clinic clinic = new BizSimProperties.Journey.Clinic();
            clinic.setDeptId(deptId);
            clinic.setDeptName(dept.getName());
            clinic.setDoctorId(n.path("doctorId").asLong(0));
            clinic.setDoctorName(n.path("doctorName").asText(""));
            clinic.setUsername(n.path("username").asText(""));
            clinic.setRoomId(n.path("roomId").asLong(0));
            clinic.setRoomName(n.path("roomName").asText(""));
            dept.getClinics().add(clinic);
        }
        return new ArrayList<>(byDept.values());
    }
}
