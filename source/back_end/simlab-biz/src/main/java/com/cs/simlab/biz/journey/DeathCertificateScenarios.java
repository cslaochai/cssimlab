package com.cs.simlab.biz.journey;

import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 死亡证明（死亡医学证明书）的四态链路用例：开证 → 审核 → 签发 → 打印 → 死因上报 → 作废 → 重开。
 *
 * <p>签发是法定出具动作，三道闸都测：未审核不能签、死亡时间必须与死亡离院同一时点、死因链Ⅰ部分与根本死因必须齐备。
 * 跑完会把本轮证明作废并重开一张草稿留给下一轮，不占用「一住院一有效证明」的名额。
 */
public final class DeathCertificateScenarios {

    private final JsonHttp http;
    private final RolePool pool;

    public DeathCertificateScenarios(JsonHttp http, RolePool pool) {
        this.http = http;
        this.pool = pool;
    }

    public List<Map<String, Object>> runAll() {
        List<Map<String, Object>> out = new ArrayList<>();
        long t0 = System.currentTimeMillis();

        RoleSession op = null;
        for (String role : List.of("respdoc", "doctor", "doctor2", "doctor3", "doctor4")) {
            RoleSession s = pool.one(role);
            if (s == null) {
                continue;
            }
            CallResult r = http.post("/patient/death/cert/listPage", s.token(),
                    http.mapper().createObjectNode().put("pageNum", 1).put("pageSize", 5).toString());
            if (r.bizCode() == 200) {
                op = s;
                break;
            }
        }
        if (op == null) {
            add(out, "开证岗位", "医生岗位可查死亡证明台账", false, "没有能查证明台账的医生岗位", cost(t0));
            return out;
        }

        // 台账盘点
        t0 = System.currentTimeMillis();
        ObjectNode q = http.mapper().createObjectNode();
        q.put("pageNum", 1);
        q.put("pageSize", 100);
        CallResult page = http.post("/patient/death/cert/listPage", op.token(), q.toString());
        if (page.bizCode() != 200) {
            add(out, "证明台账", "台账可查", false, page.message(), cost(t0));
            return out;
        }
        StringBuilder inv = new StringBuilder();
        JsonNode draft = null;
        for (JsonNode n : page.data().path("records")) {
            inv.append(n.path("certNo").asText("")).append("(")
                    .append(n.path("patientName").asText("")).append("，状态")
                    .append(n.path("certStatus").asInt()).append(") ");
            if (draft == null && n.path("certStatus").asInt(0) == 1) {
                draft = n;
            }
        }
        add(out, "证明台账", "台账可查且有一张可续跑的草稿", draft != null,
                "共 " + page.data().path("records").size() + " 张：" + inv
                        + (draft == null ? "；没有草稿证明，本轮无法跑正链" : ""), cost(t0));
        if (draft == null) {
            return out;
        }

        long admissionId = draft.path("admissionId").asLong();
        String certNo = draft.path("certNo").asText("");
        long certId = draft.path("id").asLong();

        // 开证底稿：死者快照与死亡时间
        t0 = System.currentTimeMillis();
        CallResult base = http.get("/patient/death/cert/admissionBase?admissionId=" + admissionId, op.token());
        String deathTime = base.bizCode() == 200 ? base.data().path("dischargeTime").asText("") : "";
        if (deathTime.isBlank()) {
            deathTime = base.bizCode() == 200 ? base.data().path("deathTime").asText("") : "";
        }
        boolean baseOk = base.bizCode() == 200 && !deathTime.isBlank()
                && !base.data().path("patientName").asText("").isBlank();
        add(out, "开证底稿", "带出死者快照与死亡离院时间", baseOk,
                baseOk ? "死者 " + base.data().path("patientName").asText("") + "，死亡时间 " + deathTime
                        : "底稿异常：" + base.message(), cost(t0));
        if (!baseOk) {
            return out;
        }
        // 底稿里离院时间可能带毫秒/ISO，统一截成 yyyy-MM-dd HH:mm:ss
        deathTime = normalize(deathTime);

        // 详情：现有死因链
        t0 = System.currentTimeMillis();
        CallResult detail0 = http.get("/patient/death/cert/getDetailById?id=" + certId, op.token());
        boolean detailOk = detail0.bizCode() == 200
                && detail0.data().path("certStatus").asInt(0) == 1;
        add(out, "证明详情", "草稿可回显（含死因链）", detailOk,
                detailOk ? "草稿 " + certNo + "，现有死因链 " + detail0.data().path("causes").size() + " 行"
                        : "详情异常：" + detail0.message(), cost(t0));
        if (!detailOk) {
            return out;
        }

        // 未审核直接签发 / 打印 / 上报，全应被拦
        t0 = System.currentTimeMillis();
        CallResult issueEarly = issue(op, certId);
        boolean issueEarlyRejected = issueEarly.bizCode() != 200 && issueEarly.message().contains("已审核");
        add(out, "未审核不能签发", "草稿直接签发被拒", issueEarlyRejected,
                issueEarlyRejected ? issueEarly.message() : "未被拦下：" + issueEarly.message(), cost(t0));

        t0 = System.currentTimeMillis();
        CallResult printEarly = print(op, certId);
        boolean printEarlyRejected = printEarly.bizCode() != 200 && printEarly.message().contains("已开具");
        add(out, "未签发不能打印", "草稿直接打印被拒", printEarlyRejected,
                printEarlyRejected ? printEarly.message() : "未被拦下：" + printEarly.message(), cost(t0));

        t0 = System.currentTimeMillis();
        CallResult reportEarly = report(op, certId);
        boolean reportEarlyRejected = reportEarly.bizCode() != 200 && reportEarly.message().contains("签发");
        add(out, "未签发不能上报", "草稿直接上报被拒", reportEarlyRejected,
                reportEarlyRejected ? reportEarly.message() : "未被拦下：" + reportEarly.message(), cost(t0));

        // 根本死因必须等于死因链链尾
        t0 = System.currentTimeMillis();
        CallResult wrongUnderlying = upsert(op, admissionId, certId, deathTime, "I10", true);
        boolean wrongUnderlyingRejected = wrongUnderlying.bizCode() != 200
                && wrongUnderlying.message().contains("根本死因");
        add(out, "根本死因等于链尾", "根本死因与链尾不一致被拒", wrongUnderlyingRejected,
                wrongUnderlyingRejected ? wrongUnderlying.message() : "未被拦下：" + wrongUnderlying.message(), cost(t0));

        // 审核
        t0 = System.currentTimeMillis();
        CallResult audit = audit(op, certId, "仿真实验室：死亡证明审核");
        add(out, "提交审核", "草稿→已审核", audit.bizCode() == 200,
                audit.bizCode() == 200 ? "已审核" : audit.message(), cost(t0));
        if (audit.bizCode() != 200) {
            return out;
        }

        t0 = System.currentTimeMillis();
        CallResult auditAgain = audit(op, certId, "仿真实验室：重复审核");
        boolean auditAgainRejected = auditAgain.bizCode() != 200 && auditAgain.message().contains("草稿");
        add(out, "重复审核", "已审核不能二次审核", auditAgainRejected,
                auditAgainRejected ? auditAgain.message() : "未被拦下：" + auditAgain.message(), cost(t0));

        // 死亡时间与离院不一致 → 签发被拒，再改回
        t0 = System.currentTimeMillis();
        String shifted = plusMinutes(deathTime, 1);
        CallResult shiftSave = upsert(op, admissionId, certId, shifted, null, true);
        CallResult issueShifted = shiftSave.bizCode() == 200 ? issue(op, certId) : shiftSave;
        boolean shiftRejected = shiftSave.bizCode() == 200 && issueShifted.bizCode() != 200
                && issueShifted.message().contains("死亡时间与死亡离院时间不一致");
        add(out, "死亡时间必须与离院一致", "死亡时间改晚 1 分钟后签发被拒", shiftRejected,
                shiftRejected ? issueShifted.message()
                        : "未被拦下：" + (shiftSave.bizCode() == 200 ? issueShifted.message() : shiftSave.message()),
                cost(t0));

        // 改回正确时间，同时清空死因链 → 签发被拒
        t0 = System.currentTimeMillis();
        CallResult clearSave = upsert(op, admissionId, certId, deathTime, null, true, true);
        CallResult issueNoChain = clearSave.bizCode() == 200 ? issue(op, certId) : clearSave;
        boolean noChainRejected = clearSave.bizCode() == 200 && issueNoChain.bizCode() != 200
                && issueNoChain.message().contains("死因链");
        add(out, "签发前死因链必填", "死因链清空后签发被拒", noChainRejected,
                noChainRejected ? issueNoChain.message()
                        : "未被拦下：" + (clearSave.bizCode() == 200 ? issueNoChain.message() : clearSave.message()),
                cost(t0));

        // 补回死因链并签发
        t0 = System.currentTimeMillis();
        CallResult restore = upsert(op, admissionId, certId, deathTime, null, true);
        CallResult issue = restore.bizCode() == 200 ? issue(op, certId) : restore;
        add(out, "签发", "已审核→已开具（死因链与离院时点齐备）", issue.bizCode() == 200,
                issue.bizCode() == 200 ? "已开具 " + certNo : issue.message(), cost(t0));
        if (issue.bizCode() != 200) {
            return out;
        }

        // 已开具不能改
        t0 = System.currentTimeMillis();
        CallResult modifyIssued = upsert(op, admissionId, certId, deathTime, null, true);
        boolean modifyIssuedRejected = modifyIssued.bizCode() != 200
                && (modifyIssued.message().contains("不能修改") || modifyIssued.message().contains("作废"));
        add(out, "已开具不可修改", "已开具后再改被拒", modifyIssuedRejected,
                modifyIssuedRejected ? modifyIssued.message() : "未被拦下：" + modifyIssued.message(), cost(t0));

        // 四联打印两次，计数递增
        t0 = System.currentTimeMillis();
        CallResult p1 = print(op, certId);
        CallResult p2 = p1.bizCode() == 200 ? print(op, certId) : p1;
        CallResult afterPrint = p2.bizCode() == 200
                ? http.get("/patient/death/cert/getDetailById?id=" + certId, op.token()) : p2;
        boolean printed = p1.bizCode() == 200 && p2.bizCode() == 200
                && afterPrint.bizCode() == 200 && afterPrint.data().path("printCount").asInt(0) == 2;
        add(out, "四联打印计数", "打印两次后 printCount=2", printed,
                printed ? "printCount=2，打印人 " + afterPrint.data().path("printerName").asText("")
                        : "打印异常：" + (p1.bizCode() == 200 ? p2.message() : p1.message()), cost(t0));

        // 死因上报
        t0 = System.currentTimeMillis();
        CallResult report = report(op, certId);
        boolean reported = report.bizCode() == 200;
        add(out, "死因监测上报", "已开具可上报并返回报文", reported,
                reported ? "报文长度 " + report.data().asText("").length() + "，含证明编号 "
                        + (report.data().asText("").contains(certNo) ? "是" : "否")
                        : report.message(), cost(t0));

        t0 = System.currentTimeMillis();
        CallResult reportAgain = report(op, certId);
        boolean reportAgainRejected = reportAgain.bizCode() != 200 && reportAgain.message().contains("已上报");
        add(out, "重复上报", "已上报不能二次上报（报文冻结）", reportAgainRejected,
                reportAgainRejected ? reportAgain.message() : "未被拦下：" + reportAgain.message(), cost(t0));

        // 台账回查：状态与上报态
        t0 = System.currentTimeMillis();
        ObjectNode q2 = http.mapper().createObjectNode();
        q2.put("keyword", certNo);
        q2.put("pageNum", 1);
        q2.put("pageSize", 20);
        CallResult list = http.post("/patient/death/cert/listPage", op.token(), q2.toString());
        JsonNode hit = null;
        if (list.bizCode() == 200) {
            for (JsonNode n : list.data().path("records")) {
                if (n.path("certNo").asText("").equals(certNo)) {
                    hit = n;
                    break;
                }
            }
        }
        boolean listed = hit != null && hit.path("certStatus").asInt(0) == 3
                && hit.path("reportStatus").asInt(0) == 2;
        add(out, "台账回查", "已开具且已上报可查", listed,
                listed ? certNo + " status=3 report=2" : "台账未命中或状态不符：" + list.message(), cost(t0));

        // 作废 → 重开一张草稿留给下一轮
        t0 = System.currentTimeMillis();
        CallResult voided = voidCert(op, certId, "仿真实验室：死亡证明链路用例，作废重开");
        add(out, "作废已开具", "已开具可作废", voided.bizCode() == 200,
                voided.bizCode() == 200 ? "已作废" : voided.message(), cost(t0));

        t0 = System.currentTimeMillis();
        CallResult voidAgain = voidCert(op, certId, "仿真实验室：重复作废");
        boolean voidAgainRejected = voidAgain.bizCode() != 200 && voidAgain.message().contains("已作废");
        add(out, "重复作废", "已作废不能重复作废", voidAgainRejected,
                voidAgainRejected ? voidAgain.message() : "未被拦下：" + voidAgain.message(), cost(t0));

        t0 = System.currentTimeMillis();
        CallResult reissue = http.post("/patient/death/cert/reissue?origCertId=" + certId, op.token(), "{}");
        long newId = reissue.bizCode() == 200 ? parseId(reissue) : 0;
        boolean reissued = newId > 0;
        String reissueNote = reissue.message();
        if (reissued) {
            CallResult nd = http.get("/patient/death/cert/getDetailById?id=" + newId, op.token());
            reissued = nd.bizCode() == 200
                    && nd.data().path("certStatus").asInt(0) == 1
                    && nd.data().path("origCertId").asLong(0) == certId
                    && nd.data().path("causes").size() > 0;
            reissueNote = "新草稿 " + nd.data().path("certNo").asText("") + "，死因链 "
                    + nd.data().path("causes").size() + " 行，orig_cert_id 指向原证";
        }
        add(out, "作废后重开", "按原证复制新草稿并回指原证（留作下一轮输入）", reissued,
                reissued ? reissueNote : reissue.message(), cost(t0));

        return out;
    }

    // ── 请求封装 ────────────────────────────────────────────

    /**
     * 填写/修改证明。causes=false 时不带死因链（整表清空，用于验签发闸门）。
     */
    private CallResult upsert(RoleSession s, long admissionId, long certId, String deathTime,
                              String underlyingCode, boolean withCauses) {
        return upsert(s, admissionId, certId, deathTime, underlyingCode, withCauses, false);
    }

    private CallResult upsert(RoleSession s, long admissionId, long certId, String deathTime,
                              String underlyingCode, boolean withCauses, boolean dropCauses) {
        ObjectNode b = http.mapper().createObjectNode();
        b.put("id", certId);
        b.put("admissionId", admissionId);
        b.put("deathTime", deathTime);
        b.put("deathPlace", 1);
        b.put("clinicalDiagnosis", "慢性阻塞性肺疾病急性加重、Ⅱ型呼吸衰竭");
        b.put("pastHistory", "慢性阻塞性肺疾病 10 年，高血压 8 年");
        b.put("autopsyFlag", 0);
        b.put("relativeName", "仿真家属");
        b.put("relativeRelation", "子女");
        b.put("relativePhone", "13800001234");
        if (underlyingCode != null) {
            b.put("underlyingIcdCode", underlyingCode);
        }
        ArrayNode causes = b.putArray("causes");
        if (withCauses && !dropCauses) {
            ObjectNode a = causes.addObject();
            a.put("part", 1);
            a.put("seqNo", 1);
            a.put("icdCode", "J96.0");
            a.put("icdName", "急性呼吸衰竭");
            a.put("intervalText", "1天");
            ObjectNode c = causes.addObject();
            c.put("part", 1);
            c.put("seqNo", 2);
            c.put("icdCode", "J44.9");
            c.put("icdName", "慢性阻塞性肺疾病");
            c.put("intervalText", "10年");
        }
        return http.post("/patient/death/cert/upsert", s.token(), b.toString());
    }

    private CallResult audit(RoleSession s, long id, String opinion) {
        ObjectNode b = http.mapper().createObjectNode();
        b.put("id", id);
        b.put("opinion", opinion);
        return http.post("/patient/death/cert/audit", s.token(), b.toString());
    }

    private CallResult issue(RoleSession s, long id) {
        return http.post("/patient/death/cert/issue", s.token(),
                http.mapper().createObjectNode().put("id", id).toString());
    }

    private CallResult print(RoleSession s, long id) {
        return http.post("/patient/death/cert/print", s.token(),
                http.mapper().createObjectNode().put("id", id).toString());
    }

    private CallResult report(RoleSession s, long id) {
        return http.post("/patient/death/cert/report?id=" + id, s.token(), "{}");
    }

    private CallResult voidCert(RoleSession s, long id, String reason) {
        ObjectNode b = http.mapper().createObjectNode();
        b.put("id", id);
        b.put("reason", reason);
        return http.post("/patient/death/cert/voidById", s.token(), b.toString());
    }

    // ── 工具 ────────────────────────────────────────────────

    /** 离院时间常带毫秒或 ISO 的 T，Jackson 只认空格分隔的 yyyy-MM-dd HH:mm:ss */
    private static String normalize(String time) {
        String t = time.replace('T', ' ');
        if (t.length() > 19) {
            t = t.substring(0, 19);
        }
        return t;
    }

    private static String plusMinutes(String time, int minutes) {
        java.time.LocalDateTime dt = java.time.LocalDateTime.parse(time.replace(' ', 'T'));
        return dt.plusMinutes(minutes).format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
    }

    private static long parseId(CallResult r) {
        try {
            return Long.parseLong(r.data().asText(""));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static void add(List<Map<String, Object>> out, String name, String expected,
                            boolean pass, String detail, long costMs) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("expected", expected);
        m.put("pass", pass);
        m.put("detail", detail);
        m.put("costMs", costMs);
        out.add(m);
    }

    private static long cost(long t0) {
        return System.currentTimeMillis() - t0;
    }
}
