import com.cs.simlab.biz.auth.AuthClient;
import com.cs.simlab.biz.auth.Session;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 血液净化铺底工具：给「已确诊慢性肾脏病、但还没建透析档案」的住院患者建血透档案并开第一张处方。
 *
 * <p>口径：
 * <ul>
 *   <li>读一律直连 HIS 库（只读）：候选人从 {@code biz_inpatient_diagnosis} 里按诊断挑，
 *       已建过档案（任何状态）的患者跳过——一人一档是 HIS 侧的硬约束；</li>
 *   <li>写一律走 HIS 真实接口 {@code /medicaltech/dialysis/archive/upsert} 与
 *       {@code /prescription/upsert}，用医技岗位账号（10017 持 medtech:dialysis:add）登录，
 *       不在库里直接 INSERT；</li>
 *   <li>只建档案 + 处方，不排班：排班/上机/下机交给 cssimlab 的血透巡检按节拍自己跑。</li>
 * </ul>
 *
 * <p>用法：{@code java DialysisSeeder.java [数量] [--dry-run]}
 */
public class DialysisSeeder {

    static final String HIS = "http://localhost:8080/api";
    static final String JDBC_URL = "jdbc:mysql://192.168.88.132:3306/hn_biz_his?useUnicode=true&characterEncoding=utf8&useSSL=false&serverTimezone=Asia/Shanghai&allowPublicKeyRetrieval=true";
    static final String JDBC_USER = "xz_feng";
    static final String JDBC_PWD = "Feng123456!";
    static final String ACCOUNT = "mayujuan";
    static final String PASSWORD = "123456";

    record Candidate(long patientId, String name, int gender, int age, String dxList) {
    }

    public static void main(String[] args) throws Exception {
        int want = 6;
        boolean dry = false;
        String stopNo = null;
        for (String a : args) {
            if (a.startsWith("--stop-machine=")) stopNo = a.substring("--stop-machine=".length());
            else if ("--dry-run".equals(a)) dry = true;
            else if (a.matches("\\d+")) want = Integer.parseInt(a);
        }
        if (stopNo != null) {
            stopMachine(stopNo);
            return;
        }

        List<Candidate> candidates = pickCandidates(want);
        System.out.println("候选患者（诊断已含慢性肾脏病、且无透析档案）：" + candidates.size() + " 位");
        for (Candidate c : candidates) {
            System.out.printf(Locale.ROOT, "  %d  %s  %s  %d岁  %s%n",
                    c.patientId(), c.name(), c.gender() == 1 ? "男" : "女", c.age(), c.dxList());
        }
        if (dry) {
            System.out.println("\n--dry-run：不写任何数据。");
            return;
        }
        if (candidates.isEmpty()) {
            System.out.println("没有可建档案的候选人，结束。");
            return;
        }

        JsonHttp http = new JsonHttp(HIS);
        AuthClient auth = new AuthClient(http);
        Session session = auth.login(ACCOUNT, PASSWORD);
        if (!"10017".equals(session.roleCode())) {
            for (AuthClient.PostRef post : auth.postList(session.token())) {
                if ("10017".equals(post.roleCode())) {
                    session = auth.switchPost(session.token(), post.roleCode(), post.deptId());
                    break;
                }
            }
        }
        System.out.println("\n登录：" + ACCOUNT + " 岗位=" + session.roleCode() + " 科室=" + session.deptId());
        if (!"10017".equals(session.roleCode())) {
            System.out.println("该账号没有医技岗位（10017 才带 medtech:dialysis:add），停止。");
            return;
        }

        String today = java.time.LocalDate.now().toString();
        int ok = 0;
        for (int i = 0; i < candidates.size(); i++) {
            Candidate c = candidates.get(i);
            String cause = causeOf(c);
            ObjectNode archiveBody = http.mapper().createObjectNode();
            archiveBody.put("patientId", c.patientId());
            archiveBody.put("firstDialysisDate", today);
            archiveBody.put("cause", cause);
            archiveBody.put("accessType", 1);
            archiveBody.put("accessSite", i % 2 == 0 ? "左前臂桡动脉-头静脉内瘘" : "右前臂桡动脉-头静脉内瘘");
            archiveBody.put("dialysisFreq", 3);
            archiveBody.put("remark", "维持性血液透析");

            CallResult ar = http.post("/medicaltech/dialysis/archive/upsert", session.token(), archiveBody.toString());
            if (ar.bizCode() != 200) {
                System.out.printf(Locale.ROOT, "  ✗ %s 建档失败：%s %s%n", c.name(), ar.bizCode(), ar.message());
                continue;
            }
            long archiveId = ar.data().path("id").asLong(0);
            String dialysisNo = ar.data().path("dialysisNo").asText("");

            boolean male = c.gender() == 1;
            BigDecimal dryWeight = BigDecimal.valueOf((male ? 58 : 50) + (c.age() % 8)).setScale(1, java.math.RoundingMode.HALF_UP);
            ObjectNode rxBody = http.mapper().createObjectNode();
            rxBody.put("archiveId", archiveId);
            rxBody.put("dryWeight", dryWeight);
            rxBody.put("durationMin", 240);
            rxBody.put("bloodFlow", male ? 260 : 240);
            rxBody.put("dialyzer", 3);
            rxBody.put("anticoagulant", 2);
            rxBody.put("anticoagDose", "低分子肝素钙 4000IU 透析前静脉推注");
            rxBody.put("targetUltraMl", male ? 2200 : 1800);
            rxBody.put("startDate", today);
            rxBody.put("remark", "首次处方");

            CallResult rr = http.post("/medicaltech/dialysis/prescription/upsert", session.token(), rxBody.toString());
            if (rr.bizCode() != 200) {
                System.out.printf(Locale.ROOT, "  ✗ %s 档案已建(%s) 但处方失败：%s %s%n", c.name(), dialysisNo, rr.bizCode(), rr.message());
                continue;
            }
            ok++;
            System.out.printf(Locale.ROOT, "  ✓ %s  透析号=%s  档案ID=%d  干体重=%s kg  处方ID=%s%n",
                    c.name(), dialysisNo, archiveId, dryWeight, rr.data().path("id").asText());
        }
        System.out.println("\n本次建档并开方：" + ok + " 例。排班/上机/下机由 cssimlab 血透巡检按节拍推进。");
    }

    /**
     * 停用一台机位（状态 3）：只动「还在跑测试的机位」，不删行、保留历史治疗单。
     * 排班下拉只取 status=1，停用后巡检就不会再往这台机上排人。
     */
    static void stopMachine(String machineNo) throws Exception {
        JsonHttp http = new JsonHttp(HIS);
        AuthClient auth = new AuthClient(http);
        Session session = auth.login(ACCOUNT, PASSWORD);
        if (!"10017".equals(session.roleCode())) {
            for (AuthClient.PostRef post : auth.postList(session.token())) {
                if ("10017".equals(post.roleCode())) {
                    session = auth.switchPost(session.token(), post.roleCode(), post.deptId());
                    break;
                }
            }
        }
        long id = 0;
        String room = "";
        String remark = "";
        try (Connection c = DriverManager.getConnection(JDBC_URL, JDBC_USER, JDBC_PWD);
             PreparedStatement ps = c.prepareStatement("select id, room_name, remark, status from biz_dialysis_machine where del_flag=0 and machine_no=?")) {
            ps.setString(1, machineNo);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    System.out.println("机位不存在：" + machineNo);
                    return;
                }
                id = rs.getLong(1);
                room = rs.getString(2);
                remark = rs.getString(3);
                System.out.println("当前：" + machineNo + " 状态=" + rs.getInt(4) + " 透析间=" + room);
            }
        }
        ObjectNode body = http.mapper().createObjectNode();
        body.put("id", id);
        body.put("machineNo", machineNo);
        body.put("roomName", room);
        body.put("status", 3);
        body.put("remark", remark == null ? "" : remark);
        CallResult r = http.post("/medicaltech/dialysis/machine/upsert", session.token(), body.toString());
        System.out.println("停用 " + machineNo + " → " + r.bizCode() + " " + r.message());
    }

    /** 诊断里出现糖尿病/高血压就当原发病写进建档原因，否则按慢性肾小球肾炎。 */
    static String causeOf(Candidate c) {
        String dx = c.dxList() == null ? "" : c.dxList();
        String primary;
        if (dx.contains("糖尿病")) primary = "糖尿病肾病";
        else if (dx.contains("高血压")) primary = "高血压肾损害";
        else if (dx.contains("多囊肾")) primary = "多囊肾";
        else primary = "慢性肾小球肾炎";
        return primary + "；eGFR 8~10 ml/min/1.73m²，已达透析指征，进入维持性血液透析";
    }

    static List<Candidate> pickCandidates(int want) throws Exception {
        List<Candidate> out = new ArrayList<>();
        String sql = "select a.patient_id, pt.patient_name, pt.gender, pt.age, " +
                "(select group_concat(distinct d2.icd_name separator '、') from biz_inpatient_diagnosis d2 " +
                "  join biz_admission a2 on a2.admission_id=d2.admission_id " +
                "  where a2.patient_id=a.patient_id and d2.del_flag=0) dxs " +
                "from biz_inpatient_diagnosis d join biz_admission a on a.admission_id=d.admission_id " +
                "join biz_patient pt on pt.id=a.patient_id " +
                "where d.del_flag=0 and (d.icd_name like '%慢性肾脏病4期%' or d.icd_name like '%慢性肾脏病5期%' " +
                "  or d.icd_name like '%尿毒症%' or d.icd_name like '%慢性肾衰%') " +
                "and pt.del_flag=0 and pt.death_flag=0 " +
                "and a.patient_id not in (select patient_id from biz_dialysis_patient where del_flag=0) " +
                "group by a.patient_id, pt.patient_name, pt.gender, pt.age " +
                "order by max(a.admit_time) desc limit ?";
        try (Connection c = DriverManager.getConnection(JDBC_URL, JDBC_USER, JDBC_PWD);
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setInt(1, Math.max(want, 1));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new Candidate(rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getInt(4), rs.getString(5)));
                }
            }
        }
        return out;
    }
}

