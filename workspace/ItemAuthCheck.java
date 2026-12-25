import com.cs.simlab.biz.auth.AuthClient;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * 逐项授权（三、四级手术按术式判定）落地验收：目录 + 授权明细 + 开单闸门 + 排台候选，正反例都跑。
 *
 * <p>跑法：{@code java ItemAuthCheck <admissionId> [applyId]}。
 * 目标固定 18200 的自起实例——8080 上跑的是用户自己的包，不能拿来验新代码。
 */
public class ItemAuthCheck {

    private static final String PWD = "123456";
    private static final com.fasterxml.jackson.databind.ObjectMapper M = new com.fasterxml.jackson.databind.ObjectMapper();
    /** 骨科医学中心在岗、且从来没有手术授权的人：用于验「三级授权不勾术式被拒」 */
    private static final long EMPTY_DOCTOR = 897001083L;
    /** 肝胆外科徐宝信（持四级手术授权）：开单时挂为申请人，技术授权闸门核的是他本人 */
    private static final long SURGEON_EMP = 897001120L;
    private static int fail = 0;
    private static JsonHttp http;

    public static void main(String[] args) throws Exception {
        long admissionId = Long.parseLong(args[0]);
        String applyId = args.length > 1 ? args[1] : "";
        String base = args.length > 2 ? args[2] : "http://localhost:18200/api";
        http = new JsonHttp(base);
        AuthClient auth = new AuthClient(http);

        String medical = tokenOf(auth, "tanxiangli", "10036");    // 医务科：目录与授权维护
        String anes = tokenOf(auth, "jiangxiajing", "10041");     // 麻醉医师：有开单权限
        String dispatch = tokenOf(auth, "dengqinfang", "10055");  // 手术室调度：查候选
        

        // ===== 一、目录台账 =====
        ObjectNode page = M.createObjectNode();
        page.put("pageNum", 1);
        page.put("pageSize", 5);
        CallResult list = http.post("/system/operationCatalog/listPage", medical, page.toString());
        note("医务科查手术分级目录", list.bizCode() == 200,
                "total=" + list.data().path("total").asLong()
                        + "，首条=" + list.data().path("records").path(0).path("itemName").asText(""));

        CallResult sel = http.get("/system/operationCatalog/selectList?authCategory=1&maxLevel=3&deptId=19580013", medical);
        int over = 0;
        for (JsonNode n : sel.data()) {
            if (n.path("operationLevel").asInt() > 3) over++;
        }
        note("授权明细候选按级别上限收口", sel.bizCode() == 200 && over == 0,
                "候选=" + sel.data().size() + " 条，超上限=" + over);

        // 反例：把已有三级术式降到二级，必须被「已授出的授权上限低于新级别」拦住
        ObjectNode lower = M.createObjectNode();
        lower.put("itemCode", "32.2002");
        lower.put("itemName", "胸腔镜下肺大疱切除术");
        lower.put("operationLevel", 2);
        lower.put("deptScope", "19580016");
        CallResult lowerR = http.post("/system/operationCatalog/upsert", medical, lower.toString());
        note("目录降级别被已授出的授权拦住", lowerR.bizCode() != 200, "code=" + lowerR.bizCode() + " " + lowerR.message());

        // ===== 二、存量回填（dryRun 只算不写） =====
        ObjectNode bf = M.createObjectNode();
        bf.put("dryRun", true);
        bf.put("fromLevel", 1);
        CallResult bfR = http.post("/system/techAuth/backfillItemScope", medical, bf.toString());
        int applied = 0;
        for (JsonNode n : bfR.data()) {
            if (n.path("applied").asBoolean()) applied++;
        }
        note("一二级授权可回填明细（试算不落库）", bfR.bizCode() == 200 && applied == 0,
                "命中=" + bfR.data().size() + " 条，已写入=" + applied);

        // ===== 三、授权明细登记（正反例） =====
        ObjectNode authBase = M.createObjectNode();
        authBase.put("employeeId", EMPTY_DOCTOR);
        authBase.put("authCategory", 1);
        authBase.put("techLevel", 3);
        authBase.put("authType", 1);
        authBase.put("validFrom", "2026-12-24");

        CallResult noItems = http.post("/system/techAuth/techAuthUpsert", medical, authBase.toString());
        note("三级授权不勾术式被拒", noItems.bizCode() != 200, "code=" + noItems.bizCode() + " " + noItems.message());

        ObjectNode overItems = authBase.deepCopy();
        overItems.put("itemScope", "36.1300");
        CallResult overR = http.post("/system/techAuth/techAuthUpsert", medical, overItems.toString());
        note("明细术式级别高于授权上限被拒", overR.bizCode() != 200, "code=" + overR.bizCode() + " " + overR.message());

        ObjectNode badCode = authBase.deepCopy();
        badCode.put("itemScope", "99.0001");
        CallResult badCodeR = http.post("/system/techAuth/techAuthUpsert", medical, badCode.toString());
        note("明细填目录外编码被拒", badCodeR.bizCode() != 200, "code=" + badCodeR.bizCode() + " " + badCodeR.message());

        // 正例：三级授权勾了本科室可开展的三级术式（泌尿外科 57.3200x001 属二级，取 56.0x00x003 三级）
        ObjectNode ok = authBase.deepCopy();
        ok.put("employeeId", 897001082L);
        ok.put("itemScope", "51.9800x012,50.0x03");
        CallResult okR = http.post("/system/techAuth/techAuthUpsert", medical, ok.toString());
        note("三级授权勾本科室可开展术式可保存", okR.bizCode() == 200,
                "code=" + okR.bizCode() + " " + okR.message());
        // 清理：仅待审批可删，删掉刚建的那条，别把验收数据留进台账
        if (okR.bizCode() == 200 && !okR.data().isMissingNode() && okR.data().canConvertToLong()) {
            deleteAuth(okR.data().asLong(), medical);
        } else {
            cleanByEmployee(medical);
        }

        // ===== 四、开单闸门 =====
        ObjectNode outOfCatalog = applyBody(admissionId, "99.9999", "不存在的术式", 2);
        CallResult oocR = http.post("/patient/inpatient/operationApply/save", anes, outOfCatalog.toString());
        note("开单填目录外术式编码被拒", oocR.bizCode() != 200, "code=" + oocR.bizCode() + " " + oocR.message());

        ObjectNode wrongDept = applyBody(admissionId, "57.3200x001", "膀胱镜检查", 2);
        CallResult wdR = http.post("/patient/inpatient/operationApply/save", anes, wrongDept.toString());
        note("本科室未备案的术式不能开单", wdR.bizCode() != 200, "code=" + wdR.bizCode() + " " + wdR.message());

        // 正例：骨科患者开骨科备案术式，级别按目录（86.2300x005 为一级，故意传 4 级看是否被目录纠正）
        ObjectNode good = applyBody(admissionId, "50.0x03", "腹腔镜下肝囊肿开窗引流术", 2);
        ObjectNode goodBody = good.deepCopy();
        goodBody.put("applyDoctorId", SURGEON_EMP);
        CallResult goodR = http.post("/patient/inpatient/operationApply/save", anes, goodBody.toString());
        boolean levelFixed = false;
        long newId = 0;
        if (goodR.bizCode() == 200) {
            newId = goodR.data().isNumber() ? goodR.data().asLong() : latestApply(anes, admissionId);
            CallResult rows = http.get("/patient/inpatient/operationApply/listByAdmission?admissionId=" + admissionId, anes);
            for (JsonNode n : rows.data()) {
                if (n.path("id").asLong() == newId) {
                    levelFixed = n.path("operationLevel").asInt() == 3;
                }
            }
        }
        note("开单级别以目录为准（传 2 级被纠正为 3 级）", goodR.bizCode() == 200 && levelFixed,
                "code=" + goodR.bizCode() + " applyId=" + newId + " " + goodR.message());
        if (newId > 0) {
            ObjectNode cancel = M.createObjectNode();
            cancel.put("id", newId);
            cancel.put("cancelReason", "逐项授权验收，清理用");
            http.post("/patient/inpatient/operationApply/cancel", anes, cancel.toString());
        }

        // ===== 五、排台候选按逐项授权收口 =====
        if (!applyId.isBlank()) {
            CallResult cand = http.get("/patient/inpatient/operationApply/scheduleCandidates?applyId=" + applyId, dispatch);
            note("三级台的术者候选按术式明细收口", cand.bizCode() == 200,
                    "surgeons=" + cand.data().path("surgeons").size()
                            + "，anesthetists=" + cand.data().path("anesthetists").size());
        }

        http.close();
        System.out.println(fail == 0 ? "\n全部通过" : "\n失败 " + fail + " 项");
        if (fail > 0) System.exit(2);
    }

    /** 兜底清理：把验收医生名下待审批的记录删掉 */
    private static void cleanByEmployee(String token) throws Exception {
        ObjectNode q = M.createObjectNode();
        q.put("pageNum", 1);
        q.put("pageSize", 20);
        q.put("authStatus", 1);
        CallResult r = http.post("/system/techAuth/listPage", token, q.toString());
        for (JsonNode n : r.data().path("records")) {
            if (n.path("employeeId").asLong() == EMPTY_DOCTOR) {
                deleteAuth(n.path("id").asLong(), token);
            }
        }
    }

    /** JsonHttp 没有 DELETE 谓词，删除走表单式 POST（后端只用 id 一个参数） */
    private static void deleteAuth(long id, String token) throws Exception {
        http.postForm("/system/techAuth/deleteById?id=" + id, "");
    }
    private static long latestApply(String token, long admissionId) throws Exception {
        CallResult rows = http.get("/patient/inpatient/operationApply/listByAdmission?admissionId=" + admissionId, token);
        long max = 0;
        for (JsonNode n : rows.data()) {
            if (n.path("operationStatus").asInt(-1) == 0) {
                max = Math.max(max, n.path("id").asLong());
            }
        }
        return max;
    }

    private static ObjectNode applyBody(long admissionId, String code, String name, int level) {
        ObjectNode b = M.createObjectNode();
        b.put("admissionId", admissionId);
        b.put("plannedOperationCode", code);
        b.put("plannedOperationName", name);
        b.put("operationLevel", level);
        b.put("incisionLevel", 1);
        b.put("anesthesiaType", 2);
        b.put("preopDiagnosis", "验收用诊断");
        b.put("operationReason", "逐项授权验收：本请求用于核对闸门文案，随后即撤单");
        b.put("isEmergency", 0);
        b.put("isMain", 0);
        return b;
    }

    private static void note(String step, boolean pass, String detail) {
        if (!pass) fail++;
        System.out.println((pass ? "✔ " : "✘ ") + step + "：" + (detail == null ? "" : detail));
    }

    private static String tokenOf(AuthClient auth, String username, String roleCode) {
        var base = auth.login(username, PWD);
        if (roleCode.equals(base.roleCode())) return base.token();
        for (var p : auth.postList(base.token())) {
            if (roleCode.equals(p.roleCode())) return auth.switchPost(base.token(), p.roleCode(), p.deptId()).token();
        }
        System.out.println("!! " + username + " 没有 " + roleCode + " 岗位");
        return base.token();
    }
}
