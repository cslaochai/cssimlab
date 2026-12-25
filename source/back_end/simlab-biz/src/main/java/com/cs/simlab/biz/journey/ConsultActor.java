package com.cs.simlab.biz.journey;

import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

/**
 * 普通科间 / 药学 / 其他会诊的阶段动作执行器（纯动作，不含调度与留痕）。
 *
 * <p>与 {@link NutritionActor} 平行：营养会诊走营养科入口（类别 2），这里收口类别 1/3/4。
 * 接诊与完成都必须用受邀科室本科室的医师会话——申请科室看得见单据，但不能替别科下结论，
 * 这一点在 HIS 侧按数据范围收口，仿真侧同样不拿管理员或别科账号顶。
 */
public final class ConsultActor {

    private static final Logger log = LoggerFactory.getLogger(ConsultActor.class);

    private static final ObjectMapper OM = new ObjectMapper();

    private final JsonHttp http;

    public ConsultActor(JsonHttp http) {
        this.http = http;
    }

    /**
     * 一步动作的结果。
     *
     * @param ok      业务码 200
     * @param step    动作标识（看板与留痕用，如 CONSULT_ACCEPT / CONSULT_FINISH）
     * @param message 失败原因或成功摘要，直接展示给人看
     * @param httpStatus HTTP 状态码
     * @param bizCode HIS 响应体里的 code
     * @param ms      耗时
     * @param data    响应体 data
     */
    public record Act(boolean ok, String step, String message, Integer httpStatus, Integer bizCode,
                      long ms, JsonNode data) {
    }

    /** 受邀科室工作台的会诊待办（按状态过滤，只取本科室受邀的单）。 */
    public CallResult listCall(String token, int consultStatus, long toDeptId) {
        String path = "/patient/inpatient/consultation/listPage?consultStatus=" + consultStatus
                + "&toDeptId=" + toDeptId + "&pageNum=1&pageSize=50";
        return http.get(path, token);
    }

    /**
     * 全院会诊扫描：不带 toDeptId，交给 HIS 的数据范围决定看得见哪些。
     *
     * <p>管理员（10012）是全院只读身份，这一条就是「先扫一遍全院有没有待处理的会诊」；
     * 换成科室医师 token 调它，HIS 只会返回本科室的单。
     */
    public CallResult listAllCall(String token, int consultStatus, int pageSize) {
        String path = "/patient/inpatient/consultation/listPage?consultStatus=" + consultStatus
                + "&pageNum=1&pageSize=" + Math.max(20, pageSize);
        return http.get(path, token);
    }

    /**
     * 申请科室医师提交会诊申请（类别 1-普通，HIS 侧入口钉死；科内/科间/全院由 consultType 区分）。
     *
     * @param doctorId 指定会诊医师（员工ID，0=不指定由会诊科室认领）。
     *                 <p>科内会诊在 HIS 侧已强制指定本科上级医师：不指定会被拒，
     *                 指定了也只发给该医师，不再全科广播。
     */
    public Act apply(String token, long admissionId, long toDeptId, int consultType, int isUrgent,
                     String reason, String remark, long doctorId) {
        ObjectNode b = OM.createObjectNode();
        b.put("admissionId", admissionId);
        b.put("toDeptId", toDeptId);
        b.put("consultType", consultType);
        b.put("consultCategory", 1);
        b.put("isUrgent", isUrgent);
        b.put("reason", reason);
        if (doctorId > 0) {
            b.put("doctorId", doctorId);
        }
        if (remark != null && !remark.isBlank()) {
            b.put("remark", remark);
        }
        return act("CONSULT_APPLY", "/patient/inpatient/consultation/save", token, b);
    }

    /** 申请科室医师拉本科室在院名单（listPage 按岗位数据范围只看本科室）。 */
    public CallResult inHospital(String token, long deptId, int pageSize) {
        String path = "/patient/inpatient/listPage?admitStatus=1&deptId=" + deptId
                + "&pageNum=1&pageSize=" + Math.max(20, pageSize);
        return http.get(path, token);
    }

    /** 全院科室树：递归收集 id → 科室名称，用于按受邀科室生成会诊理由。 */
    public java.util.Map<Long, String> deptNames(String adminToken) {
        java.util.Map<Long, String> out = new java.util.LinkedHashMap<>();
        CallResult r = http.get("/system/department/tree", adminToken);
        if (r.bizCode() != 200 || r.data() == null) {
            return out;
        }
        collectDepts(r.data(), out);
        return out;
    }

    private static void collectDepts(JsonNode node, java.util.Map<Long, String> out) {
        if (node == null) {
            return;
        }
        if (node.isArray()) {
            node.forEach(n -> collectDepts(n, out));
            return;
        }
        long id = node.path("id").asLong(0);
        String name = node.path("deptName").asText("");
        if (id > 0 && !name.isBlank()) {
            out.put(id, name);
        }
        JsonNode children = node.path("children");
        if (children.isArray()) {
            children.forEach(n -> collectDepts(n, out));
        }
    }

    /** 受邀科室医师接诊。 */
    public Act accept(String token, long consultationId, String remark) {
        ObjectNode b = OM.createObjectNode();
        b.put("consultationId", consultationId);
        b.put("remark", remark);
        return act("CONSULT_ACCEPT", "/patient/inpatient/consultation/accept", token, b);
    }

    /**
     * 完成会诊并落结论。
     *
     * <p>会诊时间（consultTime）不传：DTO 是 LocalDateTime，服务端没填就落当前时间；
     * 自己拼时间串反而过不了 Jackson 反序列化（和营养会诊同一口径）。
     *
     * @param conclusion 会诊结论（必填，HIS 侧强校验非空）
     */
    public Act finish(String token, long consultationId, String conclusion, String remark) {
        ObjectNode b = OM.createObjectNode();
        b.put("consultationId", consultationId);
        b.put("conclusion", conclusion);
        if (remark != null && !remark.isBlank()) {
            b.put("remark", remark);
        }
        return act("CONSULT_FINISH", "/patient/inpatient/consultation/finish", token, b);
    }

    /** 列表接口的 records：分页返回取 data.records，直接返回数组就用 data 本身。 */
    public static List<JsonNode> records(CallResult r) {
        List<JsonNode> out = new ArrayList<>();
        if (r.bizCode() != 200 || r.data() == null) {
            return out;
        }
        JsonNode d = r.data();
        JsonNode arr = d.isArray() ? d : d.path("records");
        if (arr.isArray()) {
            arr.forEach(out::add);
        }
        return out;
    }

    private Act act(String step, String path, String token, ObjectNode body) {
        long t0 = System.currentTimeMillis();
        CallResult r = http.post(path, token, body.toString());
        long ms = System.currentTimeMillis() - t0;
        boolean ok = r.bizCode() == 200;
        if (!ok) {
            log.debug("{} 失败 path={} http={} code={} msg={}", step, path, r.httpStatus(), r.bizCode(), r.message());
        }
        return new Act(ok, step, ok ? "ok" : r.message(), r.httpStatus(), r.bizCode(), ms, r.data());
    }
}
