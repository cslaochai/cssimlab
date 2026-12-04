package com.cs.simlab.web;

import com.cs.simlab.biz.auth.AuthClient;
import com.cs.simlab.biz.auth.Session;
import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 影像链路（SoD，Study of Dial-in to Delivery）观察台取数。
 *
 * <p>八个时点里，四个归 HIS（申请 / 到检 / 写报告 / 审核发布），三个归设备（上机 / 扫描 / 重建），
 * 唯一能把两边缝起来的是检查号 —— 也就是 MWL 派单用的 {@code accessionNumber}。
 * 这里按检查号把 HIS 列表和设备时点对齐，输出每单的"哪一段没留时间戳"和全样本的齐全率。
 *
 * <p>只读：不派单、不催单、不改 HIS 数据，缺哪段就如实标缺 —— 观察台的价值是暴露断点，不是粉饰齐全率。
 */
@Component
public class ImagingSodService {

    private static final Logger log = LoggerFactory.getLogger(ImagingSodService.class);

    /** 八个时点，顺序即链路顺序。 */
    public static final String[] POINT_CODES = {"apply", "arrive", "start", "scan", "recon", "report", "audit", "publish"};
    public static final String[] POINT_LABELS = {"申请", "到检", "上机", "扫描", "重建", "写报告", "审核", "发布"};

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final BizSimProperties props;
    private final InspectionSimService inspectionSim;
    private final ObjectMapper json = new ObjectMapper();

    private volatile JsonHttp http;
    private volatile AuthClient auth;
    private volatile Session session;

    public ImagingSodService(BizSimProperties props, InspectionSimService inspectionSim) {
        this.props = props;
        this.inspectionSim = inspectionSim;
    }

    /** 拉最近 {@code limit} 张影像单，按检查号对齐设备时点后返回。 */
    public Map<String, Object> report(int limit) {
        int n = Math.max(1, Math.min(limit, 50));
        Map<String, Object> out = new LinkedHashMap<>();
        JsonNode records;
        try {
            ensureLogin();
            ObjectNode body = json.createObjectNode();
            body.put("pageNum", 1);
            // 多拉一些再筛：一页里混着检验、心电，影像单占比不高
            body.put("pageSize", Math.max(n * 5, 100));
            CallResult r = http.post("/medicaltech/inspection/listPage", session.token(), body.toString());
            if (!r.transportOk()) {
                return error(out, "HIS 连接失败：" + r.raw());
            }
            if (r.bizCode() != 200) {
                return error(out, "HIS 返回 " + r.bizCode() + "：" + r.message());
            }
            records = r.data().path("records");
        } catch (Exception e) {
            return error(out, "取数异常：" + e.getMessage());
        }

        List<Map<String, Object>> rows = new ArrayList<>();
        int[] missingByPoint = new int[POINT_CODES.length];
        int filledTotal = 0;
        List<Map<String, Object>> violations = new ArrayList<>();
        int violationCount = 0;

        for (JsonNode rec : records) {
            if (ImagingModality.infer(rec) == null) {
                continue;
            }
            if (rows.size() >= n) {
                break;
            }
            String recordNo = rec.path("recordNo").asText("");
            Map<String, String> dev = inspectionSim.studyTimeline(recordNo);

            String[] at = new String[POINT_CODES.length];
            at[0] = text(rec, "createTime");
            at[1] = text(rec, "checkInTime");
            at[2] = dev.getOrDefault("start", "");
            at[3] = dev.getOrDefault("scan", "");
            at[4] = dev.getOrDefault("recon", "");
            at[5] = firstNonBlank(text(rec, "reportSignedTime"), text(rec, "executeTime"));
            at[6] = firstNonBlank(text(rec, "auditSignedTime"), text(rec, "auditTime"), text(rec, "audit2Time"));
            at[7] = text(rec, "reportTime");

            int filled = 0;
            List<Map<String, Object>> points = new ArrayList<>();
            for (int i = 0; i < POINT_CODES.length; i++) {
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("code", POINT_CODES[i]);
                p.put("label", POINT_LABELS[i]);
                p.put("at", at[i]);
                p.put("filled", !at[i].isBlank());
                points.add(p);
                if (at[i].isBlank()) {
                    missingByPoint[i]++;
                } else {
                    filled++;
                }
            }
            filledTotal += filled;

            // 时序倒挂单独记：时间戳齐全但顺序错，比缺失更难发现
            String bad = firstOrderBreach(at);
            if (!bad.isBlank()) {
                violationCount++;
                if (violations.size() < 20) {
                    Map<String, Object> v = new LinkedHashMap<>();
                    v.put("recordNo", recordNo);
                    v.put("patientName", rec.path("patientName").asText(""));
                    v.put("detail", bad);
                    violations.add(v);
                }
            }

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("recordNo", recordNo);
            row.put("patientName", rec.path("patientName").asText(""));
            row.put("itemName", rec.path("inspectionItemName").asText(""));
            row.put("deptName", rec.path("inspectionDeptName").asText(""));
            row.put("modality", ImagingModality.infer(rec));
            row.put("deviceId", dev.getOrDefault("deviceId", ""));
            row.put("status", rec.path("recordStatus").asInt(0));
            row.put("statusLabel", statusLabel(rec.path("recordStatus").asInt(0)));
            row.put("filled", filled);
            row.put("minutes", spanMinutes(at[0], lastFilled(at)));
            row.put("points", points);
            rows.add(row);
        }

        out.put("code", 200);
        out.put("samples", rows.size());
        out.put("pointsPerSample", POINT_CODES.length);
        out.put("fillRate", rows.isEmpty() ? 0.0
                : Math.round(filledTotal * 1000.0 / (rows.size() * POINT_CODES.length)) / 10.0);
        Map<String, Object> byPoint = new LinkedHashMap<>();
        for (int i = 0; i < POINT_CODES.length; i++) {
            byPoint.put(POINT_CODES[i], Map.of(
                    "label", POINT_LABELS[i],
                    "missing", missingByPoint[i]));
        }
        out.put("byPoint", byPoint);
        out.put("orderViolations", violationCount);
        out.put("violations", violations);
        out.put("rows", rows);
        log.debug("影像链路取数完成：{} 张单，齐全率 {}%", rows.size(), out.get("fillRate"));
        return out;
    }

    // ── 内部 ────────────────────────────────────────────────

    private Map<String, Object> error(Map<String, Object> out, String msg) {
        out.clear();
        out.put("code", 503);
        out.put("message", msg);
        out.put("samples", 0);
        out.put("rows", List.of());
        return out;
    }

    private void ensureLogin() {
        if (session != null && !session.token().isBlank()) {
            return;
        }
        synchronized (this) {
            if (session != null && !session.token().isBlank()) {
                return;
            }
            http = new JsonHttp(props.getBaseUrl());
            auth = new AuthClient(http);
            session = auth.login(props.getUsername(), props.getPassword());
        }
    }

    /** 取第一个顺序倒挂（后段早于前段）的说明，全对返回空串。 */
    private static String firstOrderBreach(String[] at) {
        for (int i = 1; i < at.length; i++) {
            if (at[i - 1].isBlank() || at[i].isBlank()) {
                continue;
            }
            LocalDateTime prev = parse(at[i - 1]);
            LocalDateTime cur = parse(at[i]);
            if (prev == null || cur == null) {
                continue;
            }
            if (cur.isBefore(prev)) {
                return POINT_LABELS[i] + "（" + at[i] + "）早于" + POINT_LABELS[i - 1] + "（" + at[i - 1] + "）";
            }
        }
        return "";
    }

    private static String lastFilled(String[] at) {
        for (int i = at.length - 1; i >= 0; i--) {
            if (!at[i].isBlank()) {
                return at[i];
            }
        }
        return "";
    }

    private static long spanMinutes(String from, String to) {
        LocalDateTime a = parse(from);
        LocalDateTime b = parse(to);
        if (a == null || b == null) {
            return -1;
        }
        return java.time.Duration.between(a, b).toMinutes();
    }

    private static String text(JsonNode node, String field) {
        String v = node.path(field).asText("");
        return v == null ? "" : v.trim();
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return "";
    }

    /** HIS 侧 LocalDateTime 序列化成 ISO（带 T），设备侧是空格分隔，统一成一个格式再比较。 */
    static LocalDateTime parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String s = raw.trim().replace('T', ' ');
        if (s.length() == 16) {
            s = s + ":00";
        }
        if (s.length() > 19) {
            s = s.substring(0, 19);
        }
        try {
            return LocalDateTime.parse(s, TS);
        } catch (Exception e) {
            return null;
        }
    }

    static String statusLabel(int status) {
        return switch (status) {
            case 1 -> "已登记";
            case 2 -> "已签到";
            case 3 -> "检查中";
            case 4 -> "已出结果";
            case 5 -> "已审核";
            case 6 -> "已发布";
            case 7 -> "已取消";
            default -> "未知";
        };
    }
}
