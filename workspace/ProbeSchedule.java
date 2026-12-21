import com.cs.simlab.common.http.JsonHttp;
import com.cs.simlab.biz.auth.AuthClient;
import com.fasterxml.jackson.databind.node.ObjectNode;

public class ProbeSchedule {
    public static void main(String[] args) throws Exception {
        long applyId = Long.parseLong(args[0]);
        String room = args[1];
        String start = args[2];
        String end = args[3];
        long surgeonId = Long.parseLong(args[4]);
        long anesId = Long.parseLong(args[5]);
        JsonHttp http = new JsonHttp("http://localhost:8080/api");
        AuthClient auth = new AuthClient(http);
        var base = auth.login("dengqinfang", "123456");
        System.out.println("login: role=" + base.roleCode() + " dept=" + base.deptId());
        var sw = auth.switchPost(base.token(), "10055", 19580039L);
        System.out.println("switch: role=" + sw.roleCode() + " dept=" + sw.deptId());
        ObjectNode body = http.mapper().createObjectNode();
        body.put("applyId", applyId);
        body.put("operationRoom", room);
        body.put("plannedStartTime", start);
        body.put("plannedEndTime", end);
        body.put("surgeonId", surgeonId);
        body.put("anesthetistId", anesId);
        body.put("scheduleRemark", "PROBE 排台权限验证");
        var r = http.post("/patient/inpatient/operationApply/schedule", sw.token(), body.toString());
        System.out.println("schedule: code=" + r.bizCode() + " msg=" + r.message());
        http.close();
    }
}
