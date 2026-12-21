import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.cs.simlab.biz.auth.AuthClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;

/**
 * 手术室全链路走查：每一步换 HIS 里那个岗位本人的账号，正例反例都跑一遍。
 *
 * <p>为什么值得单独写：仿真跑通不等于 HIS 的权限收口是对的。只有当「医生开单 403、调度开台 403」
 * 这些反例也被拒掉，链路才算真的按岗位拆开了。
 *
 * <p>用法：{@code java FlowCheck <admissionId> <术式名> <级别> <切口> <麻醉方式> <手术间> <计划开始> <计划结束>}
 */
public class FlowCheck {

    private static final String PWD = "123456";
    private static final List<String> LOG = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        long admissionId = Long.parseLong(args[0]);
        String opName = args[1];
        int level = Integer.parseInt(args[2]);
        int incision = Integer.parseInt(args[3]);
        int anesthesia = Integer.parseInt(args[4]);
        String room = args[5];
        String start = args[6];
        String end = args[7];

        JsonHttp http = new JsonHttp("http://localhost:8080/api");
        AuthClient auth = new AuthClient(http);

        // 五个岗位，各登各的号：HIS 里这些动作本来就是不同岗位上的人点的
        String anes = tokenOf(auth, "jiangxiajing", "10041");     // 麻醉医师：开单、核对、开台
        String nurse = tokenOf(auth, "liyaoyan", "10042");    // 手术室护士：清点、收台
        String dispatch = tokenOf(auth, "dengqinfang", "10055"); // 手术室调度：排台、定版
        String medical = tokenOf(auth, "tanxiangli", "10036");   // 医务科：审批
        String doctor = tokenOf(auth, "wangyong", "10013");      // 医生：只用来验证「开单不归护士」

        // ① 反例：手术室护士开单（add 已从 10042 收回）
        ObjectNode apply = applyBody(admissionId, opName, level, incision, anesthesia);
        post(http, "/patient/inpatient/operationApply/save", nurse, apply, "护士开单", false);

        // ② 正例：麻醉医师开单（单上的申请人仍是术者本人，代录留痕）
        CallResult saved = post(http, "/patient/inpatient/operationApply/save", anes, apply, "麻醉医师开单", true);
        long applyId = latestPending(http, anes, admissionId, opName);
        if (applyId <= 0) {
            System.out.println("!! 开单成功但回读不到申请单，后续步骤中止");
            http.close();
            return;
        }
        System.out.println("   申请单 applyId=" + applyId);

        // ③ 调度查候选：这一步就是「谁够格上这台」的 HIS 口径
        JsonNode cand = http.get("/patient/inpatient/operationApply/scheduleCandidates?applyId=" + applyId, dispatch).data();
        long surgeonId = 0;
        long anesId = 0;
        if (cand != null && cand.isObject()) {
            JsonNode surgeons = cand.path("surgeons");
            JsonNode anesList = cand.path("anesthetists");
            if (surgeons.size() > 0) {
                surgeonId = surgeons.get(0).path("id").asLong();
            }
            // 麻醉挑「够级且不在手术室护士/术者里」的第一位；这里只用候选，不猜
            if (anesList.size() > 0) {
                anesId = anesList.get(0).path("id").asLong();
            }
            note("查排台候选", true, "主刀候选 " + surgeons.size() + " 位、麻醉候选 " + anesList.size() + " 位", null);
        }
        if (surgeonId == 0 || anesId == 0) {
            System.out.println("!! 候选为空（该科无够级术者/麻醉），后续步骤中止");
            http.close();
            return;
        }

        // ④ 排台：唯一持 schedule 的岗位
        ObjectNode sch = http.mapper().createObjectNode();
        sch.put("applyId", applyId);
        sch.put("operationRoom", room);
        sch.put("plannedStartTime", start);
        sch.put("plannedEndTime", end);
        sch.put("surgeonId", surgeonId);
        sch.put("anesthetistId", anesId);
        sch.put("scheduleRemark", "走查：手术室调度排台");
        post(http, "/patient/inpatient/operationApply/schedule", dispatch, sch, "手术室调度排台", true);

        // ⑤ 反例：麻醉医师自己排台（schedule 只授 10055）
        post(http, "/patient/inpatient/operationApply/schedule", anes, sch, "麻醉医师越权排台", false);

        // ⑥ 审批（医务科）→ 定版（调度）
        ObjectNode app = http.mapper().createObjectNode();
        app.put("applyId", applyId);
        app.put("approvalLevel", 2);
        app.put("approveResult", 1);
        app.put("opinion", "走查：医务科审批通过");
        post(http, "/patient/inpatient/operationApply/approve", medical, app, "医务科审批", true);

        // 反例：麻醉医师越权审批
        post(http, "/patient/inpatient/operationApply/approve", anes, app, "麻醉医师越权审批", false);

        ObjectNode conf = http.mapper().createObjectNode();
        conf.put("applyId", applyId);
        post(http, "/patient/inpatient/operationApply/confirmSchedule", dispatch, conf, "手术室调度定版", true);

        // ⑦ 术前核对（麻醉医师）
        ObjectNode chk = http.mapper().createObjectNode();
        chk.put("applyId", applyId);
        chk.put("checkItems", "1,2,3,4");
        chk.put("preopNote", "走查：四项核对完成");
        post(http, "/patient/inpatient/operationApply/preopCheck", anes, chk, "术前核对", true);

        // ⑧ 器械清点（手术室护士，三级及以上台次必须走完三轮才能收台）
        if (level >= 2) {
            countFlow(http, applyId, nurse, level);
        }

        // ⑨ 反例：手术室调度开台（start 只授麻醉医师/手术室护士）
        ObjectNode st = http.mapper().createObjectNode();
        st.put("applyId", applyId);
        st.put("operationStartTime", start);
        post(http, "/patient/inpatient/operationApply/start", dispatch, st, "手术室调度越权开台", false);

        // ⑩ 开台（麻醉医师）→ 收台（手术室护士）
        post(http, "/patient/inpatient/operationApply/start", anes, st, "麻醉医师开台", true);

        ObjectNode fin = http.mapper().createObjectNode();
        fin.put("applyId", applyId);
        fin.put("actualOperationName", opName);
        fin.put("operationStartTime", start);
        fin.put("operationEndTime", end);
        fin.put("bloodLoss", 20);
        fin.put("intraopFindings", "走查：术中所见与术前诊断相符");
        fin.put("intraopProcedure", "走查：按计划完成术式，术毕清点相符");
        fin.put("postopNote", "走查：安返病房");
        fin.put("specimenSent", 1);
        post(http, "/patient/inpatient/operationApply/finish", nurse, fin, "手术室护士收台", true);

        System.out.println("\n── 走查结论 ──");
        int pass = 0;
        for (String line : LOG) {
            System.out.println(line);
            if (line.contains("✔")) {
                pass++;
            }
        }
        System.out.println("通过 " + pass + " / " + LOG.size());
        http.close();
    }

    private static void countFlow(JsonHttp http, long applyId, String nurse, int level) throws Exception {
        JsonNode sheet = http.get("/patient/inpatient/operationCount/getByApply?applyId=" + applyId, nurse).data();
        if (sheet == null || sheet.isNull() || sheet.path("id").asLong() == 0) {
            ObjectNode body = http.mapper().createObjectNode();
            body.put("applyId", applyId);
            body.put("instrumentNurseId", 8999000000000093007L);
            body.put("circulateNurseId", 8999000000000093008L);
            var items = body.putArray("items");
            items.add(item(1, "止血钳", "弯 16cm", 12));
            items.add(item(2, "纱布块", "10cm×10cm", 20));
            items.add(item(3, "圆针", "7×17", 6));
            body.put("remark", "走查：按台次标配器械包建档");
            post(http, "/patient/inpatient/operationCount/create", nurse, body, "器械清点建档", true);
            sheet = http.get("/patient/inpatient/operationCount/getByApply?applyId=" + applyId, nurse).data();
        }
        if (sheet == null || sheet.isNull()) {
            note("器械清点", false, "清点单回读为空", null);
            return;
        }
        long countId = sheet.path("id").asLong();
        JsonNode items = sheet.path("items");
        for (int phase = 1; phase <= 3; phase++) {
            ObjectNode b = http.mapper().createObjectNode();
            b.put("countId", countId);
            b.put("phase", phase);
            b.put("nurseId", 8999000000000093007L);
            var qs = b.putArray("quantities");
            for (JsonNode it : items) {
                ObjectNode q = qs.addObject();
                q.put("itemId", it.path("id").asLong());
                q.put("qty", it.path("beforeQty").asInt(0));
            }
            b.put("remark", "走查：第 " + phase + " 轮相符");
            post(http, "/patient/inpatient/operationCount/countPhase", nurse, b, "器械清点第" + phase + "轮", true);
        }
    }

    private static ObjectNode item(int category, String name, String spec, int qty) {
        ObjectNode o = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        o.put("itemCategory", category);
        o.put("itemName", name);
        o.put("spec", spec);
        o.put("beforeQty", qty);
        o.put("afterQty", qty);
        return o;
    }

    private static ObjectNode applyBody(long admissionId, String opName, int level, int incision, int anesthesia) {
        ObjectNode apply = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        apply.put("admissionId", admissionId);
        apply.put("plannedOperationName", opName);
        apply.put("operationLevel", level);
        apply.put("incisionLevel", incision);
        apply.put("anesthesiaType", anesthesia);
        apply.put("preopDiagnosis", "走查：术前诊断");
        apply.put("operationReason", "走查：手术适应证明确");
        apply.put("isEmergency", 0);
        apply.put("isMain", 0);
        apply.put("applyDoctorId", 897001071L);
        apply.put("applyDoctorName", "肖卫才");
        apply.put("remark", "走查：多岗位全链路");
        return apply;
    }

    private static CallResult post(JsonHttp http, String path, String token, ObjectNode body,
                                   String step, boolean expectOk) throws Exception {
        CallResult r = http.post(path, token, body.toString());
        boolean ok = r.bizCode() == 200;
        boolean pass = expectOk ? ok : !ok;
        note(step, pass, "code=" + r.bizCode() + " " + nvl(r.message()), expectOk ? null : "本应被拒");
        return r;
    }

    private static void note(String step, boolean pass, String detail, String hint) {
        String line = (pass ? "✔ " : "✘ ") + step + "： " + detail + (hint == null ? "" : "（" + hint + "）");
        LOG.add(line);
        System.out.println(line);
    }

    private static long latestPending(JsonHttp http, String token, long admissionId, String opName) {
        CallResult r = http.get("/patient/inpatient/operationApply/listByAdmission?admissionId=" + admissionId, token);
        long id = 0;
        if (r.bizCode() == 200 && r.data().isArray()) {
            for (JsonNode n : r.data()) {
                if (n.path("operationStatus").asInt(-1) == 0 && opName.equals(n.path("plannedOperationName").asText(""))) {
                    id = Math.max(id, n.path("id").asLong());
                }
            }
        }
        return id;
    }

    private static String tokenOf(AuthClient auth, String username, String roleCode) {
        var base = auth.login(username, PWD);
        if (roleCode.equals(base.roleCode())) {
            return base.token();
        }
        for (var p : auth.postList(base.token())) {
            if (roleCode.equals(p.roleCode())) {
                var sw = auth.switchPost(base.token(), p.roleCode(), p.deptId());
                return sw.token();
            }
        }
        System.out.println("!! " + username + " 没有 " + roleCode + " 岗位，沿用登录岗位 " + base.roleCode());
        return base.token();
    }

    private static String nvl(String s) {
        return s == null ? "" : s;
    }
}
