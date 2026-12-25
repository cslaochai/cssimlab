import com.cs.simlab.biz.auth.AuthClient;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * 排台候选是否按「术式明细」收口：拿三张在排的三级单分别查候选，对比术式与科室。
 *
 * <p>跑法：{@code java CandidateProbe <applyId,applyId,...>}
 */
public class CandidateProbe {

    public static void main(String[] args) throws Exception {
        String base = args.length > 1 ? args[1] : "http://localhost:18200/api";
        JsonHttp http = new JsonHttp(base);
        AuthClient auth = new AuthClient(http);
        var s = auth.login("dengqinfang", "123456");
        String token = s.token();
        if (!"10055".equals(s.roleCode())) {
            for (var p : auth.postList(token)) {
                if ("10055".equals(p.roleCode())) {
                    token = auth.switchPost(token, p.roleCode(), p.deptId()).token();
                    break;
                }
            }
        }
        for (String id : args[0].split(",")) {
            CallResult r = http.get("/patient/inpatient/operationApply/scheduleCandidates?applyId=" + id, token);
            JsonNode d = r.data();
            StringBuilder sb = new StringBuilder();
            for (JsonNode n : d.path("surgeons")) {
                sb.append(n.path("employeeName").asText("")).append(' ');
            }
            StringBuilder ab = new StringBuilder();
            for (JsonNode n : d.path("anesthetists")) {
                ab.append(n.path("employeeName").asText("")).append(' ');
            }
            System.out.println("apply=" + id + " code=" + d.path("plannedOperationCode").asText("")
                    + " level=" + d.path("operationLevel").asInt(-1)
                    + " | code=" + r.bizCode() + " " + (r.bizCode() == 200 ? "" : r.message())
                    + " | 术者[" + sb.toString().trim() + "]"
                    + " | 麻醉[" + ab.toString().trim() + "]");
        }
        http.close();
    }
}
