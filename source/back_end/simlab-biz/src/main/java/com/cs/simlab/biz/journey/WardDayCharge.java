package com.cs.simlab.biz.journey;

import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * 住院床日费用：按天补记与住院日绑定的基础费用。
 *
 * <p>药品、检验、检查、治疗和耗材属于医嘱执行费用，由 HIS 医嘱执行链路按执行记录计费；
 * 日清单补账不再按固定套餐叠加这些项目，避免“医嘱执行一次 + 床日套餐一次”的双算。
 */
public final class WardDayCharge {

    private WardDayCharge() {
    }

    /**
     * 划账幂等键：入院ID 取低位再拼天数，避免 19 位雪花 ID ×100 溢出 Long。
     * 同一天重跑拿到同一 sourceId，HIS 侧判重不会重复记账。
     */
    public static long sourceId(long admissionId, int day) {
        return (admissionId % 100_000_000_000L) * 1_000L + Math.max(0, Math.min(day, 999));
    }

    /**
     * 普通病区每日固定床日项目：床位、护理、住院诊查。
     *
     * @param admissionId 住院ID，保留参数供调用方按患者扩展稳定差异
     * @param day         住院第几天（0 起）
     */
    public static List<String[]> basket(long admissionId, int day) {
        return List.of(
                new String[]{"BED-3", "床位费（三人间）", "7", "45.00", "日", "1", "1"},
                new String[]{"NUR-L1", "一级护理", "7", "40.00", "日", "1", "1"},
                new String[]{"IPD-ZC", "住院诊查费", "7", "25.00", "日", "1", "1"}
        );
    }

    /**
     * 给一位在院患者补记某一天的床日费用，返回成功笔数。
     */
    public static int chargeDay(JsonHttp http, RoleSession operator, long admissionId, long patientId,
                                String patientNo, String patientName, Long deptId, String deptName,
                                Long doctorId, String doctorName, int day, String remark) {
        return chargeRows(http, operator, admissionId, patientId, patientNo, patientName, deptId, deptName,
                doctorId, doctorName, day, null, basket(admissionId, day), remark);
    }

    /**
     * 按给定费用行补记某一天费用；bookTime 非空时落到指定日期（补历史日缺失的日清单）。
     */
    public static int chargeRows(JsonHttp http, RoleSession operator, long admissionId, long patientId,
                                 String patientNo, String patientName, Long deptId, String deptName,
                                 Long doctorId, String doctorName, int day, LocalDateTime bookTime,
                                 List<String[]> rows, String remark) {
        if (operator == null || rows == null || rows.isEmpty()) {
            return 0;
        }
        long srcId = sourceId(admissionId, day);
        int ok = 0;
        for (String[] row : rows) {
            ObjectNode body = http.mapper().createObjectNode();
            body.put("patientId", patientId);
            body.put("patientNo", patientNo == null ? "" : patientNo);
            body.put("patientName", patientName);
            body.put("encounterType", 2);
            body.put("encounterId", admissionId);
            if (deptId != null && deptId > 0) {
                body.put("deptId", deptId);
            }
            if (deptName != null && !deptName.isBlank()) {
                body.put("deptName", deptName);
            }
            if (doctorId != null && doctorId > 0) {
                body.put("doctorId", doctorId);
            }
            if (doctorName != null && !doctorName.isBlank()) {
                body.put("doctorName", doctorName);
            }
            body.put("itemType", Integer.parseInt(row[2]));
            body.put("itemCode", row[0]);
            body.put("itemName", row[1]);
            body.put("unit", row[4]);
            body.put("price", new BigDecimal(row[3]));
            body.put("quantity", new BigDecimal(row[5]));
            body.put("sourceType", 8);
            body.put("sourceId", srcId);
            body.put("catalogType", Integer.parseInt(row[6]));
            if (bookTime != null) {
                body.put("bookTime", bookTime.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
            }
            body.put("remark", remark);
            CallResult r = http.post("/charge/feeRecord/book", operator.token(), body.toString());
            if (r.bizCode() == 200) {
                ok++;
            }
        }
        return ok;
    }
}
