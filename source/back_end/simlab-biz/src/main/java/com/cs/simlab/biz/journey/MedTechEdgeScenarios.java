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
 * 医技闭环的边角：状态机能不能被跳过、报告发布后还能不能被改。
 *
 * <p>检验/检查报告一旦发布就是法律文书，改结果、重复审核、没拍完先出报告这几件事
 * 在真实医院都是质控红线。这里全部用负向试探：不该通过的必须被拒。
 */
public final class MedTechEdgeScenarios {

    private static final int LAB_REGISTERED = 1;
    private static final int LAB_SAMPLED = 2;
    private static final int LAB_REVIEWED = 6;
    private static final int LAB_RELEASED = 7;

    private static final int INSP_REGISTERED = 1;
    private static final int INSP_IN_PROGRESS = 3;
    private static final int INSP_REPORTED = 5;

    private final JsonHttp http;
    private final RolePool pool;
    private final EdgeScenarios edge;

    public MedTechEdgeScenarios(JsonHttp http, RolePool pool, EdgeScenarios edge) {
        this.http = http;
        this.pool = pool;
        this.edge = edge;
    }

    public List<Map<String, Object>> runAll() {
        this.edge.ensurePharmacyStock();
        List<Map<String, Object>> out = new ArrayList<>();
        out.add(guard("未接收标本不能录结果", "标本没到检验科（状态 1/2）时录结果必须被拒；无此类样本时退化为验签一致性校验", this::labResultBeforeReceive));
        out.add(guard("已审核报告不能再改结果", "报告审核后改结果必须被拒，否则报告可被篡改", this::labResultAfterReview));
        out.add(guard("已审核报告重复审核", "同一份报告二次审核必须被拒或幂等不改", this::labRepeatAudit));
        out.add(guard("已发布报告可验签", "发布态报告 verifyPdf 应能取到验签信息", this::labVerifyReleased));
        out.add(guard("检查未拍完不能出报告", "检查状态 1/2 直接审核必须被拒", this::inspectionAuditBeforeShot));
        out.add(guard("检查报告重复审核", "已出报告（状态 4）再审核必须被拒", this::inspectionRepeatAudit));
        return out;
    }

    // ── 检验 ───────────────────────────────────────────────

    private String labResultBeforeReceive() {
        RoleSession lab = pool.one("lab");
        if (lab == null) {
            return "FAIL:缺检验岗位账号";
        }
        JsonNode target = labRecordWithStatus(lab, LAB_REGISTERED, LAB_SAMPLED);
        if (target == null) {
            // 现网数据里检验记录都是一路走完接收的，造不出「未接收」样本；
            // 退而验签同一份已发布报告两次，结果必须一致（报告被改过这里就会变）
            return labVerifyStable(lab);
        }
        long recordId = target.path("id").asLong();
        CallResult r = http.post("/medicaltech/laboratory/inputResult", lab.token(),
                labResultBody(lab, recordId).toString());
        if (r.bizCode() == 200) {
            return "FAIL:标本未接收（状态 " + target.path("recordStatus").asInt(0) + "）直接录结果成功了";
        }
        return null;
    }

    private String labVerifyStable(RoleSession lab) {
        JsonNode released = labRecordWithStatus(lab, LAB_RELEASED);
        if (released == null) {
            return "SKIP:既无未接收样本也无已发布报告，无法验证";
        }
        long recordId = released.path("id").asLong();
        CallResult one = http.get("/medicaltech/laboratory/verifyPdf?recordId=" + recordId, lab.token());
        CallResult two = http.get("/medicaltech/laboratory/verifyPdf?recordId=" + recordId, lab.token());
        if (one.bizCode() != 200 || two.bizCode() != 200) {
            return "FAIL:验签接口失败：" + one.message() + "/" + two.message();
        }
        if (!one.data().equals(two.data())) {
            return "FAIL:同一份报告两次验签结果不一致，报告可能被改过";
        }
        return null;
    }

    private String labResultAfterReview() {
        RoleSession lab = pool.one("lab");
        if (lab == null) {
            return "FAIL:缺检验岗位账号";
        }
        JsonNode target = labRecordWithStatus(lab, LAB_REVIEWED, LAB_RELEASED);
        if (target == null) {
            return "SKIP:没有已审核/已发布的检验记录";
        }
        long recordId = target.path("id").asLong();
        CallResult r = http.post("/medicaltech/laboratory/inputResult", lab.token(),
                labResultBody(lab, recordId).toString());
        if (r.bizCode() == 200) {
            return "FAIL:已审核报告（状态 " + target.path("recordStatus").asInt(0) + "）还能改结果";
        }
        return null;
    }

    private String labRepeatAudit() {
        RoleSession lab = pool.one("lab");
        if (lab == null) {
            return "FAIL:缺检验岗位账号";
        }
        JsonNode target = labRecordWithStatus(lab, LAB_REVIEWED, LAB_RELEASED);
        if (target == null) {
            return "SKIP:没有已审核/已发布的检验记录";
        }
        long recordId = target.path("id").asLong();
        ObjectNode body = http.mapper().createObjectNode();
        body.put("recordId", recordId);
        body.put("auditBy", "仿真审核");
        body.put("pin", edge.props().getJourney().getSignPin());
        CallResult r = http.post("/medicaltech/laboratory/audit", lab.token(), body.toString());
        if (r.bizCode() == 200) {
            return "FAIL:已审核报告（状态 " + target.path("recordStatus").asInt(0) + "）能被重复审核";
        }
        return null;
    }

    private String labVerifyReleased() {
        RoleSession lab = pool.one("lab");
        if (lab == null) {
            return "FAIL:缺检验岗位账号";
        }
        JsonNode target = labRecordWithStatus(lab, LAB_RELEASED);
        if (target == null) {
            return "SKIP:没有已发布（状态 7）的检验报告";
        }
        CallResult r = http.get("/medicaltech/laboratory/verifyPdf?recordId="
                + target.path("id").asLong(), lab.token());
        if (r.bizCode() != 200) {
            return "FAIL:已发布报告验签接口失败：" + r.message();
        }
        return null;
    }

    // ── 检查 ───────────────────────────────────────────────

    private String inspectionAuditBeforeShot() {
        RoleSession inspection = pool.one("inspection");
        if (inspection == null) {
            return "FAIL:缺检查岗位账号";
        }
        JsonNode target = inspRecordWithStatus(inspection, INSP_REGISTERED, INSP_IN_PROGRESS);
        if (target == null) {
            return "SKIP:没有未拍完（状态 1/2）的检查记录";
        }
        CallResult r = http.post("/medicaltech/inspection/audit", inspection.token(),
                inspAuditBody(target.path("id").asLong()).toString());
        if (r.bizCode() == 200) {
            return "FAIL:检查状态 " + target.path("recordStatus").asInt(0) + " 就能出报告（没拍完先出报告）";
        }
        return null;
    }

    private String inspectionRepeatAudit() {
        RoleSession radioaudit = pool.one("radioaudit");
        if (radioaudit == null) {
            return "FAIL:缺放射审核账号";
        }
        JsonNode target = inspRecordWithStatus(radioaudit, INSP_REPORTED);
        if (target == null) {
            return "SKIP:没有已出报告（状态 4）的检查记录";
        }
        CallResult r = http.post("/medicaltech/inspection/audit", radioaudit.token(),
                inspAuditBody(target.path("id").asLong()).toString());
        if (r.bizCode() == 200) {
            return "FAIL:已出报告的检查还能再审核一次";
        }
        return null;
    }

    // ── 公共 ───────────────────────────────────────────────

    private JsonNode labRecordWithStatus(RoleSession lab, int... statuses) {
        CallResult list = http.post("/medicaltech/laboratory/listPage", lab.token(),
                http.mapper().createObjectNode().put("pageNum", 1).put("pageSize", 100).toString());
        if (list.bizCode() != 200) {
            return null;
        }
        for (JsonNode n : list.data().path("records")) {
            int st = n.path("recordStatus").asInt(0);
            for (int want : statuses) {
                if (st == want) {
                    return n;
                }
            }
        }
        return null;
    }

    private JsonNode inspRecordWithStatus(RoleSession who, int... statuses) {
        CallResult list = http.post("/medicaltech/inspection/listPage", who.token(),
                http.mapper().createObjectNode().put("pageNum", 1).put("pageSize", 100).toString());
        if (list.bizCode() != 200) {
            return null;
        }
        for (JsonNode n : list.data().path("records")) {
            int st = n.path("recordStatus").asInt(0);
            for (int want : statuses) {
                if (st == want) {
                    return n;
                }
            }
        }
        return null;
    }

    private ObjectNode labResultBody(RoleSession lab, long recordId) {
        ObjectNode body = http.mapper().createObjectNode();
        body.put("recordId", recordId);
        body.put("executeBy", "仿真检验");
        body.put("pin", edge.props().getJourney().getSignPin());
        ArrayNode items = body.putArray("results");
        CallResult d = http.get("/medicaltech/laboratory/getDetailById?recordId=" + recordId, lab.token());
        if (d.bizCode() == 200) {
            for (JsonNode it : d.data().path("results")) {
                ObjectNode row = items.addObject();
                row.put("laboratoryItemId", it.path("laboratoryItemId").asLong());
                row.put("laboratoryItemCode", it.path("laboratoryItemCode").asText(""));
                row.put("laboratoryItemName", it.path("laboratoryItemName").asText(""));
                row.put("resultValue", "5.2");
                row.put("resultUnit", it.path("resultUnit").asText(""));
                row.put("abnormalFlag", 0);
            }
        }
        return body;
    }

    private ObjectNode inspAuditBody(long recordId) {
        ObjectNode body = http.mapper().createObjectNode();
        body.put("recordId", recordId);
        body.put("auditBy", "仿真审核");
        body.put("pin", edge.props().getJourney().getSignPin());
        return body;
    }

    private Map<String, Object> guard(String name, String expected, Probe probe) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("expected", expected);
        try {
            long t0 = System.currentTimeMillis();
            String err = probe.run();
            m.put("pass", err == null);
            m.put("detail", err == null ? "符合预期" : err);
            m.put("costMs", System.currentTimeMillis() - t0);
        } catch (Exception e) {
            m.put("pass", false);
            m.put("detail", "异常：" + e.getMessage());
            m.put("costMs", 0);
        }
        return m;
    }

    @FunctionalInterface
    private interface Probe {
        String run() throws Exception;
    }
}






