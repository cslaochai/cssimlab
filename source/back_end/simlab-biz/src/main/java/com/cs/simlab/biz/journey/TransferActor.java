package com.cs.simlab.biz.journey;

import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;

/**
 * 转科（住院转科管理）业务接口的薄封装。
 *
 * <p>只做「谁、带什么参数、调哪个 HIS 接口」，不做编排、不判号段/状态：
 * 发起（申请）必须用转出科室医师会话，接收/撤销必须用对应科室自己的会话——
 * 登录哪个人由上层 {@code TransferService} 决定，HIS 按科室数据范围校验权限。
 */
public final class TransferActor {

    /** HIS 住院转科单状态：0 待接收，1 已接收，2 已取消。 */
    public static final int STATUS_PENDING = 0;
    public static final int STATUS_DONE = 1;
    public static final int STATUS_CANCELLED = 2;

    /** 转科类型：1 普通转科，2 急诊转科，3 转入ICU，4 ICU转出（口径以 HIS 字典为准）。 */
    public static final int TYPE_NORMAL = 1;
    public static final int TYPE_EMERGENCY = 2;
    public static final int TYPE_TO_ICU = 3;
    public static final int TYPE_FROM_ICU = 4;

    public static final int BED_FREE = 1;

    private final JsonHttp http;

    public TransferActor(JsonHttp http) {
        this.http = http;
    }

    // ── 只读查询 ────────────────────────────────────────────

    /** 全院待接收转科单（管理员/护士长这类全院范围账号看得到所有科室）。 */
    public CallResult pendingAll(String token, int pageSize) {
        return http.get("/patient/inpatient/transferRecord/listPage?transferStatus=" + STATUS_PENDING
                + "&pageNum=1&pageSize=" + pageSize, token);
    }

    /** 转入本科室的待接收转科单（转入科室医师自己的视角）。 */
    public CallResult pendingToDept(String token, long toDeptId, int pageSize) {
        return http.get("/patient/inpatient/transferRecord/listPage?transferStatus=" + STATUS_PENDING
                + "&toDeptId=" + toDeptId + "&pageNum=1&pageSize=" + pageSize, token);
    }

    /** 某张住院单的全部转科记录（含已接收/已取消），用来让住院状态机跟随患者当前科室。 */
    public CallResult listByAdmission(String token, long admissionId) {
        return http.get("/patient/inpatient/transferRecord/listByAdmission?admissionId=" + admissionId, token);
    }

    /** 本科室在院患者列表（医师会话按科室数据范围过滤）。 */
    public CallResult inHospital(String token, int pageNum, int pageSize) {
        return http.get("/patient/inpatient/listPage?admitStatus=1&pageNum=" + pageNum
                + "&pageSize=" + pageSize, token);
    }

    /** 病区列表：带 deptId / deptName / freeBeds，用来给转科挑接收病区。 */
    public CallResult wards(String token) {
        return http.get("/patient/inpatient/ward/list", token);
    }

    /** 某病区的空闲床位。 */
    public CallResult freeBeds(String token, long wardId) {
        return http.get("/patient/inpatient/bed/list?wardId=" + wardId + "&bedStatus=" + BED_FREE, token);
    }

    // ── 写动作 ──────────────────────────────────────────────

    /** 转出科室医师发起转科申请；成功时 data 是转科单号。 */
    public Act save(String token, long admissionId, long toDeptId, long toWardId, long toBedId,
                    int transferType, String transferReason) {
        ObjectNode body = http.mapper().createObjectNode();
        body.put("admissionId", admissionId);
        body.put("toDeptId", toDeptId);
        body.put("toWardId", toWardId);
        body.put("toBedId", toBedId);
        body.put("transferType", transferType);
        body.put("transferReason", transferReason);
        return Act.of("申请转科", http.post("/patient/inpatient/transferRecord/save", token, body.toString()));
    }

    /** 转入科室医师接收转科：HIS 在同一事务里换科室、换床位、写流转记录。 */
    public Act accept(String token, long transferId, String remark) {
        ObjectNode body = http.mapper().createObjectNode();
        body.put("transferId", transferId);
        if (remark != null && !remark.isBlank()) {
            body.put("remark", remark);
        }
        return Act.of("接收转科", http.post("/patient/inpatient/transferRecord/accept", token, body.toString()));
    }

    /** 转出科室医师撤销/取消待接收的转科申请（患者还留在原病区原床位）。 */
    public Act cancel(String token, long transferId, String cancelReason) {
        ObjectNode body = http.mapper().createObjectNode();
        body.put("transferId", transferId);
        body.put("cancelReason", cancelReason);
        return Act.of("取消转科", http.post("/patient/inpatient/transferRecord/cancel", token, body.toString()));
    }

    // ── 小工具 ──────────────────────────────────────────────

    /** 一次写动作的结果。 */
    public record Act(boolean ok, String step, String message, Integer httpStatus, Integer bizCode,
                      long ms, JsonNode data) {
        static Act of(String step, CallResult r) {
            boolean ok = r.bizCode() == 200;
            return new Act(ok, step, r.message(), r.httpStatus(), r.bizCode(), r.elapsedMs(), r.data());
        }
    }

    /** 取列表结果里的 records（不是列表或没数据时返回空表）。 */
    public static List<JsonNode> records(JsonNode data) {
        List<JsonNode> out = new ArrayList<>();
        JsonNode arr = data == null ? null : data.path("records");
        if (arr != null && arr.isArray()) {
            arr.forEach(out::add);
        }
        return out;
    }

    /**
     * 取长整型字段：HIS 的 Long 主键统一按字符串序列化，asText 再解析
     * 对数字节点和文本节点都成立，避免 asLong 在文本节点上的口径差异。
     */
    public static long longOf(JsonNode n, String field) {
        if (n == null) {
            return 0L;
        }
        String v = n.path(field).asText("0").trim();
        if (v.isEmpty() || "null".equals(v)) {
            return 0L;
        }
        try {
            return Long.parseLong(v);
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    /** 取数组节点（data 直接是数组时），用于床位列表这类不分页接口。 */
    public static ArrayNode arrayOf(JsonNode data) {
        if (data != null && data.isArray()) {
            return (ArrayNode) data;
        }
        return null;
    }
}