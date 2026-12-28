package com.cs.simlab.persist.hisread;

import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.cs.simlab.common.http.ReadDelegator;
import com.cs.simlab.persist.hisread.mapper.HisReadMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * GET 读取的库直读委托：把「读 HIS」从接口切到直连 HIS 库。
 *
 * <p>口径：**读直连库、写走 HIS 接口**。凡是「某张表里的事实」（病区、床位、人员、目录、
 * 单据、报告……）都从库读，一条 SQL 取全，不受接口分页/数据范围影响；会话身份（当前登录人）、
 * 公钥、服务端算出来的东西没有表可读，仍走接口——本类对这些路径返回 {@code null}，
 * {@link JsonHttp#get} 就会照旧发 HTTP。
 *
 * <p>返回结果与接口同形（{@code {code:200,message:"success",data:[...]}}），调用点不用改：
 * 这也是为什么挂在 {@link JsonHttp} 入口而不是逐个 service 改。
 */
@Component
public class HisReadDelegator implements ReadDelegator {

    private static final Logger log = LoggerFactory.getLogger(HisReadDelegator.class);

    /** 出参时间格式：与 HIS CommonJacksonConfig 的 DATETIME/DATE/TIME_PATTERN 对齐。 */
    private static final DateTimeFormatter DATETIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss");

    private final HisReadMapper mapper;
    private final ObjectMapper json = new ObjectMapper();

    public HisReadDelegator(HisReadMapper mapper) {
        this.mapper = mapper;
    }

    /** 注册到 JsonHttp：40 多个 service 各自 new 的实例都从这里拿到委托。 */
    @PostConstruct
    void register() {
        JsonHttp.setReadDelegator(this);
        log.info("HIS 读已切换为库直读：病区/床位/药品目录/检验检查目录/住院名单/结算单详情（会话身份、公钥、PDF 校验仍走接口）");
    }

    @Override
    public CallResult read(String path, String token) {
        if (path == null || path.isBlank()) {
            return null;
        }
        int q = path.indexOf('?');
        String base = q < 0 ? path : path.substring(0, q);
        String query = q < 0 ? "" : path.substring(q + 1);
        switch (base) {
            case "/patient/inpatient/ward/list":
                return ok(mapper.wards());
            case "/patient/inpatient/bed/list":
                return ok(mapper.beds(longParam(query, "wardId"), longParam(query, "deptId"),
                        intParam(query, "bedStatus")));
            case "/system/drug/selectList": {
                Integer type = intParam(query, "drugType");
                return ok(mapper.drugSelectList(type == null ? 1 : type));
            }
            case "/system/medical-item/laboratory/selectList":
                return ok(mapper.laboratorySelectList());
            case "/system/medical-item/inspection/selectList":
                return ok(mapper.inspectionSelectList());
            case "/patient/inpatient/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.max(1, intOr(intParam(query, "pageSize"), 10));
                List<Map<String, Object>> rows = mapper.admissionPage(intParam(query, "admitStatus"),
                        longParam(query, "deptId"), longParam(query, "patientId"),
                        (pageNum - 1) * pageSize, pageSize);
                return okPage(rows, pageNum, pageSize);
            }
            case "/charge/settlementBill/getDetailById": {
                Long id = longParam(query, "id");
                Map<String, Object> bill = id == null ? null : mapper.settlementBill(id);
                if (bill == null) {
                    // 账单不存在：交回接口，让接口按业务口径回错误码，不在这里编 200
                    return null;
                }
                ObjectNode data = rowNode(bill);
                data.set("items", rowsArray(mapper.settlementBillItems(id)));
                data.set("txns", rowsArray(mapper.paymentTxns(id)));
                return okObject(data);
            }
            case "/schedule/slotList": {
                Long scheduleId = longParam(query, "scheduleId");
                return scheduleId == null ? null : ok(mapper.clinicSlots(scheduleId));
            }
            case "/prescription/getByPatientId": {
                Long patientId = longParam(query, "patientId");
                return patientId == null ? null : ok(mapper.prescriptions(patientId, longParam(query, "registId")));
            }
            case "/medicaltech/laboratory/getDetailById": {
                Long recordId = longParam(query, "recordId");
                Map<String, Object> record = recordId == null ? null : mapper.laboratoryRecord(recordId);
                if (record == null) {
                    return null;
                }
                ObjectNode data = json.createObjectNode();
                data.set("record", rowNode(record));
                data.set("results", rowsArray(mapper.laboratoryResults(recordId)));
                data.putNull("report");
                data.set("images", json.createArrayNode());
                return okObject(data);
            }
            case "/patient/inpatient/detail": {
                Long admissionId = longParam(query, "admissionId");
                Map<String, Object> admission = admissionId == null ? null : mapper.admissionDetail(admissionId);
                if (admission == null) {
                    return null;
                }
                Map<String, Object> summary = mapper.inpatientSummary(admissionId);
                ObjectNode data = json.createObjectNode();
                data.set("admission", rowNode(admission));
                data.set("summary", summary == null ? json.createObjectNode() : rowNode(summary));
                data.set("diagnoses", rowsArray(mapper.inpatientDiagnoses(admissionId)));
                data.set("operations", rowsArray(mapper.inpatientOperations(admissionId)));
                return okObject(data);
            }
            case "/system/ward/selectList":
                return ok(mapper.wardSelectList());
            case "/system/department/getById": {
                Long deptId = longParam(query, "deptId");
                Map<String, Object> dept = deptId == null ? null : mapper.departmentById(deptId);
                return dept == null ? null : okObject(rowNode(dept));
            }
            case "/patient/inpatient/transferRecord/listByAdmission": {
                Long admissionId = longParam(query, "admissionId");
                return admissionId == null ? null : ok(mapper.transfersByAdmission(admissionId));
            }
            case "/patient/inpatient/transferRecord/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.max(1, intOr(intParam(query, "pageSize"), 10));
                return okPage(mapper.transferPage(intParam(query, "transferStatus"),
                        longParam(query, "toDeptId"), longParam(query, "fromDeptId"),
                        longParam(query, "admissionId"), (pageNum - 1) * pageSize, pageSize),
                        pageNum, pageSize);
            }
            case "/system/employee/listPage": {
                int pageNum = Math.max(1, intOr(intParam(query, "pageNum"), 1));
                int pageSize = Math.max(1, intOr(intParam(query, "pageSize"), 10));
                List<Map<String, Object>> rows = mapper.employees(longParam(query, "deptId"),
                        textParam(query, "empName"), intParam(query, "status"),
                        intParam(query, "employmentStatus"), (pageNum - 1) * pageSize, pageSize);
                attachPosts(rows);
                return okPage(rows, pageNum, pageSize);
            }
            default:
                // 没有表可读（会话身份、公钥、PDF 校验、服务端计算结果…）：交回 HTTP
                return null;
        }
    }

    /** 库行 → 接口同形的分页响应（{@code data = {records, total, current, size}}）。 */
    private CallResult okPage(List<Map<String, Object>> rows, int pageNum, int pageSize) {
        ObjectNode body = json.createObjectNode();
        body.put("code", 200);
        body.put("message", "success");
        ObjectNode data = body.putObject("data");
        data.set("records", rowsArray(rows));
        data.put("total", rows.size());
        data.put("current", pageNum);
        data.put("size", pageSize);
        return new CallResult(200, "library", body, 0L);
    }

    /** 库行 → 接口同形的成功响应。id 类字段转字符串（HIS 出参用 ToStringSerializer 防 JS 丢精度）。 */
    private CallResult ok(List<Map<String, Object>> rows) {
        ObjectNode body = json.createObjectNode();
        body.put("code", 200);
        body.put("message", "success");
        body.set("data", rowsArray(rows));
        return new CallResult(200, "library", body, 0L);
    }

    /** 单对象出参（详情类接口）：{@code data} 一个对象，调用方自己往里塞子表。 */
    private CallResult okObject(ObjectNode data) {
        ObjectNode body = json.createObjectNode();
        body.put("code", 200);
        body.put("message", "success");
        body.set("data", data);
        return new CallResult(200, "library", body, 0L);
    }

    private ArrayNode rowsArray(List<Map<String, Object>> rows) {
        ArrayNode data = json.createArrayNode();
        for (Map<String, Object> row : rows) {
            data.add(rowNode(row));
        }
        return data;
    }

    /** 单行 → 接口同形对象（列名下划线转驼峰，id 类转字符串）。 */
    private ObjectNode rowNode(Map<String, Object> row) {
        ObjectNode node = json.createObjectNode();
        for (Map.Entry<String, Object> e : row.entrySet()) {
            String key = camel(e.getKey());
            Object v = e.getValue();
            if (v == null) {
                node.putNull(key);
            } else if (v instanceof LocalDateTime t) {
                // 与 HIS 出参口径逐字一致（CommonJacksonConfig：yyyy-MM-dd HH:mm:ss），
                // 别让库直读吐 ISO 的 T 分隔，调用方按空格格式解析会静默退回兜底时间
                node.put(key, t.format(DATETIME_FMT));
            } else if (v instanceof LocalDate d) {
                node.put(key, d.format(DATE_FMT));
            } else if (v instanceof Timestamp ts) {
                node.put(key, ts.toLocalDateTime().format(DATETIME_FMT));
            } else if (v instanceof java.sql.Date sd) {
                node.put(key, sd.toLocalDate().format(DATE_FMT));
            } else if (v instanceof java.sql.Time st) {
                node.put(key, st.toLocalTime().format(TIME_FMT));
            } else if (v instanceof List<?> list) {
                ArrayNode arr = json.createArrayNode();
                for (Object o : list) {
                    if (o instanceof Map<?, ?> mm) {
                        Map<String, Object> cast = new LinkedHashMap<>();
                        mm.forEach((k, vv) -> cast.put(String.valueOf(k), vv));
                        arr.add(rowNode(cast));
                    } else if (o != null) {
                        arr.addPOJO(o);
                    }
                }
                node.set(key, arr);
            } else if (v instanceof BigDecimal bd) {
                // 金额/单价：原样保留小数（转 long 会把 0.50 截成 0）
                if (isIdKey(key)) {
                    node.put(key, bd.toPlainString());
                } else {
                    node.put(key, bd);
                }
            } else if (v instanceof Double d) {
                node.put(key, d);
            } else if (v instanceof Float f) {
                node.put(key, f);
            } else if (isIdKey(key) && v instanceof Number n) {
                node.put(key, String.valueOf(n.longValue()));
            } else if (v instanceof Number n) {
                node.put(key, n.longValue());
            } else if (v instanceof Boolean b) {
                node.put(key, b);
            } else {
                node.put(key, String.valueOf(v));
            }
        }
        return node;
    }

    /** {@code payable_amount} → {@code payableAmount}；已是驼峰的原样返回。 */
    private String camel(String column) {
        if (column == null || column.indexOf('_') < 0) {
            return column;
        }
        StringBuilder sb = new StringBuilder(column.length());
        boolean upper = false;
        for (int i = 0; i < column.length(); i++) {
            char c = column.charAt(i);
            if (c == '_') {
                upper = true;
            } else if (upper) {
                sb.append(Character.toUpperCase(c));
                upper = false;
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /** 员工行挂上岗位子数组 {@code posts}（HIS 出参里岗位是嵌套的，库读要自己拼）。 */
    private void attachPosts(List<Map<String, Object>> rows) {
        if (rows == null || rows.isEmpty()) {
            return;
        }
        List<Long> ids = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            if (row.get("id") instanceof Number n) {
                ids.add(n.longValue());
            }
        }
        if (ids.isEmpty()) {
            return;
        }
        Map<Long, List<Map<String, Object>>> byEmp = new HashMap<>();
        for (Map<String, Object> post : mapper.employeePosts(ids)) {
            Object empId = post.get("employeeId");
            long key = empId instanceof Number n ? n.longValue() : 0L;
            byEmp.computeIfAbsent(key, k -> new ArrayList<>()).add(post);
        }
        for (Map<String, Object> row : rows) {
            long empId = row.get("id") instanceof Number n ? n.longValue() : 0L;
            row.put("posts", byEmp.getOrDefault(empId, List.of()));
        }
    }

    /** URL 参数原文（中文按 UTF-8 解回，别把 %E5%BC%A0 直接塞进 LIKE）。 */
    private String textParam(String query, String name) {
        String v = param(query, name);
        if (v == null || v.isBlank()) {
            return null;
        }
        try {
            return URLDecoder.decode(v, StandardCharsets.UTF_8);
        } catch (RuntimeException e) {
            return v;
        }
    }

    private int intOr(Integer v, int fallback) {
        return v == null ? fallback : v;
    }

    private boolean isIdKey(String key) {
        return key.endsWith("Id") || "id".equals(key);
    }

    private Long longParam(String query, String name) {
        String v = param(query, name);
        if (v == null || v.isBlank()) {
            return null;
        }
        try {
            return Long.valueOf(v.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private Integer intParam(String query, String name) {
        String v = param(query, name);
        if (v == null || v.isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(v.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private String param(String query, String name) {
        if (query == null || query.isBlank()) {
            return null;
        }
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            if (pair.substring(0, eq).equals(name)) {
                return pair.substring(eq + 1);
            }
        }
        return null;
    }
}
