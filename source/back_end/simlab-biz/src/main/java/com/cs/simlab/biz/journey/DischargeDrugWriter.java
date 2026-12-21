package com.cs.simlab.biz.journey;

import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * 出院带药：药剂师开单 → 药房窗口发药。
 *
 * <p>HIS 的出院带药模块只授给药剂师（10016）add/edit 权限，医生会话开不了单——这也是真实流程里的岗位分工：
 * 医师在出院小结写带药医嘱，药师据处方开带药单、窗口发药。
 *
 * <p>幂等：已有带药单的（出院环节中途失败重试）只补发药，不重复开单；全部已发药直接返回成功。
 *
 * <p>数据权限：药剂师岗位按全院数据范围收口（sql615），病区/ICU 的住院单都能开单发药，
 * 不再出现「单开得出来、发不出去」。
 */
public final class DischargeDrugWriter {

    /** 带药明细：{通用名, 规格, 单次剂量, 单位, 数量, 用法, 天数}。 */
    private static final String[][] MEDS = {
            {"雷贝拉唑钠肠溶片", "10mg×7片/盒", "10mg", "盒", "1", "每日一次，早餐前整片吞服", "7"},
            {"乙酰半胱氨酸泡腾片", "0.6g×10片/盒", "0.6g", "盒", "2", "每日两次，温水冲服", "10"}
    };

    private DischargeDrugWriter() {
    }

    /**
     * @param remark 写进带药单的备注（区分 ICU 转出 / 普通病区出院）
     */
    public static Result write(JsonHttp http, RolePool pool, long admissionId, String remark) {
        RoleSession pharmacist = pool.one("pharmacist");
        if (pharmacist == null) {
            return new Result(false, "缺药剂师会话，出院带药跳过", 0);
        }
        try {
            List<String> pending = new ArrayList<>();
            boolean hasAny = false;
            CallResult exist = http.get("/patient/dischargeDrug/selectList?admissionId=" + admissionId,
                    pharmacist.token());
            if (exist.bizCode() == 200 && exist.data() != null && exist.data().isArray()) {
                for (JsonNode d : exist.data()) {
                    hasAny = true;
                    if (d.path("dispenseStatus").asInt(0) == 1) {
                        pending.add(d.path("id").asText(""));
                    }
                }
            }
            if (!hasAny) {
                for (String[] m : MEDS) {
                    ObjectNode b = http.mapper().createObjectNode();
                    b.put("admissionId", admissionId);
                    b.put("drugName", m[0]);
                    b.put("spec", m[1]);
                    b.put("dosage", m[2]);
                    b.put("unit", m[3]);
                    b.put("quantity", new BigDecimal(m[4]));
                    b.put("usageText", m[5]);
                    b.put("days", Integer.parseInt(m[6]));
                    b.put("remark", remark);
                    CallResult r = http.post("/patient/dischargeDrug/upsert", pharmacist.token(), b.toString());
                    if (r.bizCode() == 200 && r.data() != null) {
                        pending.add(r.data().path("id").asText(""));
                    } else {
                        return new Result(false, "出院带药开单失败（" + m[0] + "）：" + r.message(), 0);
                    }
                }
            }
            if (pending.isEmpty()) {
                return new Result(true, "带药单已存在且全部已发药", 0);
            }
            ObjectNode dis = http.mapper().createObjectNode();
            ArrayNode ids = dis.putArray("ids");
            pending.forEach(ids::add);
            dis.put("remark", "仿真：出院带药窗口发药");
            CallResult r = http.post("/patient/dischargeDrug/dispense", pharmacist.token(), dis.toString());
            if (r.bizCode() != 200) {
                return new Result(false, "出院带药发药失败：" + r.message(), 0);
            }
            return new Result(true, "药房开具并发出 " + pending.size() + " 种出院带药", pending.size());
        } catch (Exception e) {
            return new Result(false, "出院带药异常：" + e.getMessage(), 0);
        }
    }

    /** 带药结果：ok=false 只留痕，不阻断出院（药房侧问题不该把临床闭环卡死）。 */
    public record Result(boolean ok, String message, int count) {
    }
}
