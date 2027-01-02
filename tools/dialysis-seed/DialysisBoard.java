import com.cs.simlab.biz.auth.AuthClient;
import com.cs.simlab.biz.auth.Session;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * 血液净化中心的「页面数据」自检：用血透岗位账号拉日看板、今日台账与工作量统计，
 * 证明前端几个页签点开就是有数的（不改任何数据）。
 */
public class DialysisBoard {

    static final String HIS = "http://localhost:8080/api";

    public static void main(String[] args) throws Exception {
        JsonHttp http = new JsonHttp(HIS);
        AuthClient auth = new AuthClient(http);
        Session s = auth.login("mayujuan", "123456");
        if (!"10017".equals(s.roleCode())) {
            for (AuthClient.PostRef p : auth.postList(s.token())) {
                if ("10017".equals(p.roleCode())) {
                    s = auth.switchPost(s.token(), p.roleCode(), p.deptId());
                    break;
                }
            }
        }
        String today = java.time.LocalDate.now().toString();

        CallResult board = http.get("/medicaltech/dialysis/session/board", s.token());
        JsonNode b = board.data();
        System.out.println("日看板 code=" + board.bizCode() + " 日期=" + b.path("date").asText("")
                + " 今日例次=" + b.path("sessionCount").asInt() + " 已完成=" + b.path("doneCount").asInt());
        String[] names = {"slot1", "slot2", "slot3"};
        int i = 1;
        for (String key : names) {
            int occupied = 0;
            StringBuilder who = new StringBuilder();
            for (JsonNode cell : b.path(key)) {
                if (cell.path("sessionId").asLong(0) > 0) {
                    occupied++;
                    who.append(cell.path("machineNo").asText()).append("=")
                            .append(cell.path("patientName").asText("")).append(" ");
                }
            }
            System.out.println("  时段" + i++ + " 机位格=" + b.path(key).size() + " 已占=" + occupied + " " + who);
        }

        CallResult list = http.post("/medicaltech/dialysis/session/listPage", s.token(),
                "{\"pageNum\":1,\"pageSize\":20,\"startDate\":\"" + today + "\",\"endDate\":\"" + today + "\"}");
        System.out.println("\n今日透析单台账 code=" + list.bizCode() + " 共 " + list.data().path("total").asLong() + " 条");
        for (JsonNode n : list.data().path("records")) {
            System.out.printf("  %s %s 时段%d 机位%s 状态%d 上机=%s 下机=%s 超滤=%s%n",
                    n.path("sessionNo").asText(), n.path("patientName").asText(), n.path("timeSlot").asInt(),
                    n.path("machineNo").asText(), n.path("status").asInt(),
                    n.path("onTime").asText("-"), n.path("offTime").asText("-"),
                    n.path("ultraMl").asText("-"));
        }

        ObjectNode q = http.mapper().createObjectNode();
        q.put("startDate", today);
        q.put("endDate", today);
        CallResult stats = http.post("/medicaltech/dialysis/stats", s.token(), q.toString());
        System.out.println("\n工作量统计 code=" + stats.bizCode() + "\n" + stats.data().toPrettyString());
    }
}
