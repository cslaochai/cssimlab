package com.cs.simlab.biz.journey;

import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * 日间手术链路动作执行器（纯 HTTP 动作，不含调度与留痕）。
 *
 * <p>与 {@link ConsultActor} / {@link NutritionActor} 平行：每个动作都由调用方传入
 * 真实岗位会话 token（医生 10013 开单/评估/安排/完成；病区护士 10014/10021 离院/随访），
 * 不在这里兜底登录，也不允许管理员代做。
 */
public final class DaySurgeryActor {

    private static final ObjectMapper OM = new ObjectMapper();

    private final JsonHttp http;

    public DaySurgeryActor(JsonHttp http) {
        this.http = http;
    }

    /**
     * 一步动作的结果。
     *
     * @param ok         业务码 200
     * @param step       动作标识（看板与留痕用）
     * @param message    失败原因或成功摘要
     * @param httpStatus HTTP 状态码
     * @param bizCode    HIS 响应体里的 code
     * @param ms         耗时
     * @param data       响应体 data
     */
    public record Act(boolean ok, String step, String message, Integer httpStatus, Integer bizCode,
                      long ms, JsonNode data) {
    }

    private Act act(String step, String path, String token, ObjectNode body) {
        long t0 = System.currentTimeMillis();
        CallResult r = http.post(path, token, body == null ? "{}" : body.toString());
        long ms = System.currentTimeMillis() - t0;
        boolean ok = r.httpStatus() == 200 && r.bizCode() == 200;
        return new Act(ok, step, r.message(), r.httpStatus(), r.bizCode(), ms, r.data());
    }

    /** 本科室已启用的准入术式（doctor token 受数据范围限制，只返回本科室目录）。 */
    public CallResult items(String token) {
        return http.get("/patient/daySurgery/itemSelectList", token);
    }

    /** 医生工作台日间手术列表：openOnly=true 只看在办（待评估/评估通过/已安排/术后观察）。 */
    public CallResult listOpen(String token, int pageSize) {
        ObjectNode b = OM.createObjectNode();
        b.put("pageNum", 1);
        b.put("pageSize", Math.max(20, pageSize));
        b.put("openOnly", true);
        return http.post("/patient/daySurgery/listPage", token, b.toString());
    }

    /** 医生工作台日间手术列表：按状态查（已出院 5 / 已转住院 7 的随访待办）。 */
    public CallResult listByStatus(String token, int status, int pageSize) {
        ObjectNode b = OM.createObjectNode();
        b.put("pageNum", 1);
        b.put("pageSize", Math.max(20, pageSize));
        b.put("status", status);
        return http.post("/patient/daySurgery/listPage", token, b.toString());
    }

    /** 患者主档候选（登录即可查，出参脱敏；仿真只用 id/name/gender/age）。 */
    public CallResult patients(String token, int pageNum, int pageSize) {
        ObjectNode b = OM.createObjectNode();
        b.put("pageNum", Math.max(1, pageNum));
        b.put("pageSize", Math.max(20, pageSize));
        return http.post("/patient/patient/listPage", token, b.toString());
    }

    /** 预约登记（新增）：入参 doctorId 是术者员工 ID，HIS 会按术式级别校验手术授权。 */
    public Act apply(String token, long itemId, long patientId, long deptId, long doctorId,
                     String planSurgeryDate, String remark) {
        ObjectNode b = OM.createObjectNode();
        b.put("itemId", itemId);
        b.put("patientId", patientId);
        b.put("deptId", deptId);
        b.put("doctorId", doctorId);
        b.put("planSurgeryDate", planSurgeryDate);
        if (remark != null && !remark.isBlank()) {
            b.put("remark", remark);
        }
        return act("DAY_SURGERY_APPLY", "/patient/daySurgery/applyUpsert", token, b);
    }

    /** 术前评估：evalResult 1-通过 / 0-不通过。 */
    public Act evaluate(String token, long id, int evalResult, String evalRemark) {
        ObjectNode b = OM.createObjectNode();
        b.put("id", id);
        b.put("evalResult", evalResult);
        b.put("evalRemark", evalRemark);
        return act("DAY_SURGERY_EVALUATE", "/patient/daySurgery/evaluate", token, b);
    }

    /** 手术安排：anesthesiaType 1-全麻 2-椎管内 3-神经阻滞 4-局麻 5-其他。 */
    public Act arrange(String token, long id, String surgeryTime, String operatingRoom, int seqNo,
                       int anesthesiaType, String surgeon) {
        ObjectNode b = OM.createObjectNode();
        b.put("id", id);
        b.put("surgeryTime", surgeryTime);
        b.put("operatingRoom", operatingRoom);
        b.put("seqNo", seqNo);
        b.put("anesthesiaType", anesthesiaType);
        b.put("surgeon", surgeon);
        return act("DAY_SURGERY_ARRANGE", "/patient/daySurgery/arrange", token, b);
    }

    /** 完成手术登记：surgeryEndTime 是 yyyy-MM-dd HH:mm:ss。 */
    public Act finish(String token, long id, String surgeryEndTime) {
        ObjectNode b = OM.createObjectNode();
        b.put("id", id);
        if (surgeryEndTime != null && !surgeryEndTime.isBlank()) {
            b.put("surgeryEndTime", surgeryEndTime);
        }
        return act("DAY_SURGERY_FINISH", "/patient/daySurgery/finishSurgery", token, b);
    }

    /** 离院登记：leaveType 1-按时离院 3-非计划再入院（2 转普通住院走转住院接口）。 */
    public Act discharge(String token, long id, int leaveType, String dischargeTime, String dischargeRemark) {
        ObjectNode b = OM.createObjectNode();
        b.put("id", id);
        b.put("leaveType", leaveType);
        if (dischargeTime != null && !dischargeTime.isBlank()) {
            b.put("dischargeTime", dischargeTime);
        }
        if (dischargeRemark != null && !dischargeRemark.isBlank()) {
            b.put("dischargeRemark", dischargeRemark);
        }
        return act("DAY_SURGERY_DISCHARGE", "/patient/daySurgery/discharge", token, b);
    }

    /** 取消登记：content 为取消原因（必填）。 */
    public Act cancel(String token, long id, String content) {
        ObjectNode b = OM.createObjectNode();
        b.put("id", id);
        b.put("content", content);
        return act("DAY_SURGERY_CANCEL", "/patient/daySurgery/cancel", token, b);
    }

    /** 出院后 24h 随访：followType 随访方式码，result 随访结果码。 */
    public Act follow(String token, long id, int followType, int result, String content) {
        ObjectNode b = OM.createObjectNode();
        b.put("id", id);
        b.put("followType", followType);
        b.put("result", result);
        if (content != null && !content.isBlank()) {
            b.put("content", content);
        }
        return act("DAY_SURGERY_FOLLOW", "/patient/daySurgery/follow", token, b);
    }
}