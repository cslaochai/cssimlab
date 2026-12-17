package com.cs.simlab.biz.journey;

import com.cs.simlab.biz.persona.DeptProfile;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 住院域的边角：一个人能不能住两张床、床能不能被两个人占、没结算能不能出院、
 * 出院时间能不能倒着填、出院后床位到底放没放出来。
 *
 * <p>住院是 HIS 里最贵的一段账（一天床位费、护理费、医嘱执行都在里面），状态一旦错位，
 * 后面结算和病案首页全部跟着错。这里每条都直接读床位/入院记录的真实状态，不看接口返回的文案。
 */
public final class InpatientEdgeScenarios {

    private static final int BED_FREE = 1;
    private static final int ADMIT_IN_HOSPITAL = 1;
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

    private final JsonHttp http;
    private final RolePool pool;
    private final EdgeScenarios edge;
    /** 最近一次造数失败的原因，用来把 SKIP 说得具体一点，别让「找不到空床」盖住 403/接口变了。 */
    private String lastReason = "";

    public InpatientEdgeScenarios(JsonHttp http, RolePool pool, EdgeScenarios edge) {
        this.http = http;
        this.pool = pool;
        this.edge = edge;
    }

    public List<Map<String, Object>> runAll() {
        this.edge.ensurePharmacyStock();
        List<Map<String, Object>> out = new ArrayList<>();
        out.add(guard("同一患者不能两次入院", "已有在院记录的患者再办入院必须被拒", this::duplicateAdmit));
        out.add(guard("占用床位不能重复分床", "已占用的床位分给第二个人必须被拒", this::bedOccupiedRejects));
        out.add(guard("未结算不能出院", "没走住院结算就办出院必须被拒（欠费结算不算未结算）", this::dischargeBeforeSettle));
        out.add(guard("出院时间不能早于入院", "倒填出院时间必须被拒", this::dischargeTimeBackwards));
        out.add(guard("跨病区换床被拒", "换床只能在本病区内，跨科要走转科", this::transferCrossWardRejects));
        out.add(guard("出院后床位放回池子", "出院结算完成后床位回到空闲，下一位患者能直接入住", this::bedReleasedAfterDischarge));
        out.add(guard("未签评估不放行", "结算完成但没有已签的出院评估单，出院必须被拒", this::dischargeWithoutAssessment));
        return out;
    }

    // ── 用例 ───────────────────────────────────────────────

    private String duplicateAdmit() {
        RoleSession doctor = doc();
        if (doctor == null) {
            return "FAIL:缺医生岗位账号";
        }
        Placement p = place(doctor);
        if (p == null) {
            return "SKIP:" + (lastReason.isEmpty() ? "找不到空床或可入院患者" : lastReason);
        }
        try {
            CallResult again = admit(doctor, p.patientId, p);
            if (again.bizCode() == 200) {
                return "FAIL:同一患者办了两次入院（第二张床 " + p.bedNo + "）";
            }
            if (!contains(again.message(), "在院")) {
                return "FAIL:拒绝理由没说是已有在院记录：" + again.message();
            }
        } finally {
            settleAndDischarge(p);
        }
        return null;
    }

    private String bedOccupiedRejects() {
        RoleSession doctor = doc();
        if (doctor == null) {
            return "FAIL:缺医生岗位账号";
        }
        Placement first = place(doctor);
        if (first == null) {
            return "SKIP:" + (lastReason.isEmpty() ? "找不到空床或可入院患者" : lastReason);
        }
        try {
            Set<Long> taken = new HashSet<>(inHospitalPatients(doctor));
            taken.add(first.patientId);
            long otherPatient = pickPatient(doctor, taken);
            if (otherPatient <= 0) {
                return "SKIP:凑不出第二位可入院患者";
            }
            CallResult r = admit(doctor, otherPatient, first);
            if (r.bizCode() == 200) {
                return "FAIL:已占用的床位 " + first.bedNo + " 又分给了另一位患者";
            }
            if (!contains(r.message(), "床位")) {
                return "FAIL:拒绝理由没指向床位：" + r.message();
            }
        } finally {
            settleAndDischarge(first);
        }
        return null;
    }

    private String dischargeBeforeSettle() {
        RoleSession doctor = doc();
        if (doctor == null) {
            return "FAIL:缺医生岗位账号";
        }
        Placement p = place(doctor);
        if (p == null) {
            return "SKIP:" + (lastReason.isEmpty() ? "找不到空床或可入院患者" : lastReason);
        }
        try {
            ObjectNode body = dischargeBody(p, LocalDateTime.now());
            CallResult r = http.post("/patient/inpatient/discharge", doctor.token(), body.toString());
            if (r.bizCode() == 200) {
                return "FAIL:没做住院结算就出院成功了（账单从此追不到）";
            }
            if (!contains(r.message(), "结算")) {
                return "FAIL:拒绝理由没说是结算问题：" + r.message();
            }
        } finally {
            settleAndDischarge(p);
        }
        return null;
    }

    private String dischargeTimeBackwards() {
        RoleSession doctor = doc();
        if (doctor == null) {
            return "FAIL:缺医生岗位账号";
        }
        Placement p = place(doctor);
        if (p == null) {
            return "SKIP:" + (lastReason.isEmpty() ? "找不到空床或可入院患者" : lastReason);
        }
        try {
            ObjectNode body = dischargeBody(p, p.admitTime.minusHours(2));
            CallResult r = http.post("/patient/inpatient/discharge", doctor.token(), body.toString());
            if (r.bizCode() == 200) {
                return "FAIL:出院时间可以填到入院之前（住院天数会算成负数）";
            }
            if (!contains(r.message(), "早于")) {
                return "FAIL:拒绝理由没说是时间倒置：" + r.message();
            }
        } finally {
            settleAndDischarge(p);
        }
        return null;
    }

    private String transferCrossWardRejects() {
        RoleSession doctor = doc();
        if (doctor == null) {
            return "FAIL:缺医生岗位账号";
        }
        Placement first = place(doctor);
        if (first == null) {
            return "SKIP:" + (lastReason.isEmpty() ? "找不到空床或可入院患者" : lastReason);
        }
        try {
            JsonNode otherWard = wardWithFreeBed(doctor, first.wardId);
            if (otherWard == null) {
                return "SKIP:只有一个病区有空床，造不出跨病区换床";
            }
            JsonNode otherBed = freeBedIn(doctor, otherWard.path("wardId").asLong());
            if (otherBed == null) {
                return "SKIP:另一个病区没有空床";
            }
            ObjectNode body = http.mapper().createObjectNode();
            body.put("admissionId", first.admissionId);
            body.put("newBedId", otherBed.path("bedId").asLong());
            body.put("newWardId", otherWard.path("wardId").asLong());
            body.put("reason", "边角用例：跨病区换床");
            CallResult r = http.post("/patient/inpatient/transfer", doctor.token(), body.toString());
            if (r.bizCode() == 200) {
                return "FAIL:换床直接跨了病区（" + first.wardName + " → "
                        + otherWard.path("wardName").asText("") + "），绕过转科流程";
            }
            if (!contains(r.message(), "病区")) {
                return "FAIL:拒绝理由没提到病区：" + r.message();
            }
        } finally {
            settleAndDischarge(first);
        }
        return null;
    }

    private String bedReleasedAfterDischarge() {
        RoleSession doctor = doc();
        if (doctor == null) {
            return "FAIL:缺医生岗位账号";
        }
        Placement p = place(doctor);
        if (p == null) {
            return "SKIP:" + (lastReason.isEmpty() ? "找不到空床或可入院患者" : lastReason);
        }
        Placement next = null;
        try {
            String settleErr = settle(p);
            if (settleErr != null) {
                return "FAIL:" + settleErr;
            }
            ObjectNode body = dischargeBody(p, LocalDateTime.now());
            CallResult r = http.post("/patient/inpatient/discharge", doctor.token(), body.toString());
            if (r.bizCode() != 200) {
                return "FAIL:结算后出院失败：" + r.message();
            }
            p.disposed = true;
            if (!isBedFree(doctor, p.wardId, p.bedId)) {
                return "FAIL:出院后床位 " + p.bedNo + " 仍是占用状态，床放不回来";
            }
            next = placeOn(doctor, p);
            if (next == null) {
                return "SKIP:凑不出第二位可入院患者";
            }
            if (next.admissionId <= 0) {
                return "FAIL:床位空闲但下一位患者住不进去";
            }
        } finally {
            if (next != null) {
                settleAndDischarge(next);
            }
            if (!p.disposed) {
                settleAndDischarge(p);
            }
        }
        return null;
    }

    /** 结算做完、评估单没签，出院必须被拒；被拒之后床位也不能被提前释放。 */
    private String dischargeWithoutAssessment() {
        RoleSession doctor = doc();
        if (doctor == null) {
            return "FAIL:缺医生岗位账号";
        }
        Placement p = place(doctor);
        if (p == null) {
            return "SKIP:" + (lastReason.isEmpty() ? "找不到空床或可入院患者" : lastReason);
        }
        try {
            String settleErr = settle(p);
            if (settleErr != null) {
                return "FAIL:" + settleErr;
            }
            CallResult r = http.post("/patient/inpatient/discharge", doctor.token(),
                    dischargeBody(p, LocalDateTime.now()).toString());
            if (r.bizCode() == 200) {
                return "FAIL:没签出院评估单就出院成功了（判定被绕过）";
            }
            if (!contains(r.message(), "评估")) {
                return "FAIL:拒单原因不是缺评估：" + r.message();
            }
            if (isBedFree(doctor, p.wardId, p.bedId)) {
                return "FAIL:出院被拒但床位被提前释放";
            }
        } finally {
            settleAndDischarge(p);
        }
        return null;
    }

    // ── 脚手架 ─────────────────────────────────────────────

    private static final class Placement {
        long patientId;
        long admissionId;
        long wardId;
        long bedId;
        String wardName = "";
        String bedNo = "";
        long deptId;
        String diagnosisName = "";
        String diagnosisCode = "";
        LocalDateTime admitTime = LocalDateTime.now();
        boolean disposed;
    }

    private Placement place(RoleSession doctor) {
        JsonNode ward = wardWithFreeBed(doctor, 0);
        if (ward == null) {
            return null;
        }
        return placeInWard(doctor, ward, 0);
    }

    /** 在同一病区的指定床位放一位患者：用于验证出院释放后床位能直接被下一位入住。 */
    private Placement placeOn(RoleSession doctor, Placement freed) {
        // 必须回到刚腾床的那个病区验「原床可再入住」，不能随机换病区
        JsonNode ward = wardById(doctor, freed.wardId);
        if (ward == null) {
            lastReason = "病区 " + freed.wardId + " 已取不到";
            return null;
        }
        return placeInWard(doctor, ward, freed.bedId);
    }

    /** 收得下该患者的空闲病区：新生儿科只收 28 天内、儿科 14 岁以内、妇科/产科只收女性。 */
    private JsonNode wardFitting(RoleSession doctor, int age, int ageDays, int gender) {
        CallResult r = http.get("/patient/inpatient/ward/list", doctor.token());
        if (r.bizCode() != 200 || !r.data().isArray()) {
            return null;
        }
        List<JsonNode> wards = new ArrayList<>();
        r.data().forEach(wards::add);
        return WardPicker.pickFitting(wards, age, ageDays, gender);
    }

    private JsonNode wardById(RoleSession doctor, long wardId) {
        CallResult r = http.get("/patient/inpatient/ward/list", doctor.token());
        if (r.bizCode() != 200 || !r.data().isArray()) {
            return null;
        }
        for (JsonNode w : r.data()) {
            if (w.path("wardId").asLong() == wardId) {
                return w;
            }
        }
        return null;
    }

    private JsonNode wardWithFreeBed(RoleSession doctor, long excludeWardId) {
        CallResult r = http.get("/patient/inpatient/ward/list", doctor.token());
        if (r.bizCode() != 200) {
            lastReason = "病区列表取不到（" + r.bizCode() + " " + r.message() + "）";
            return null;
        }
        if (!r.data().iterator().hasNext()) {
            lastReason = "病区列表为空";
            return null;
        }
        List<JsonNode> wards = new ArrayList<>();
        for (JsonNode w : r.data()) {
            long wardId = w.path("wardId").asLong();
            if (excludeWardId > 0 && wardId == excludeWardId) {
                continue;
            }
            wards.add(w);
        }
        // 边角用例默认按成年人口径挑病区：不往新生儿科/产科这类特殊病区塞人
        JsonNode ward = WardPicker.pickFitting(wards, 30, 30 * 365, 0);
        if (ward == null) {
            lastReason = "没有收得下该患者的空闲病区";
        }
        return ward;
    }

    private JsonNode freeBedIn(RoleSession doctor, long wardId) {
        CallResult beds = http.get("/patient/inpatient/bed/list?wardId=" + wardId + "&bedStatus=" + BED_FREE,
                doctor.token());
        if (beds.bizCode() != 200) {
            return null;
        }
        for (JsonNode b : beds.data()) {
            if (b.path("bedStatus").asInt(0) == BED_FREE) {
                return b;
            }
        }
        return null;
    }

    private Placement placeInWard(RoleSession doctor, JsonNode ward, long preferBedId) {
        // 住院患者本来就在门诊有就诊记录，直接走一次真实挂号拿到的这个人一定不在院，
        // 比翻患者档案页可靠（档案页还按岗位科室收口，经常是空的）。
        // 先拿到人，再定病区和诊断：人住不进的病区不能硬塞，否则就会出现二十几岁的
        // 「新生儿黄疸」、男性住进产科这种脏数据。
        EdgeScenarios.Ctx visit = edge.newVisit();
        int age = visit != null && visit.error == null ? visit.age : 30;
        int gender = visit != null && visit.error == null ? visit.persona.gender() : 0;
        int ageDays = age * 365;
        if (!DeptProfile.admits(ward.path("deptName").asText(""), age, gender)) {
            if (preferBedId > 0) {
                lastReason = "指定病区 " + ward.path("deptName").asText("") + " 不收该患者（" + age + "岁）";
                return null;
            }
            JsonNode fit = wardFitting(doctor, age, ageDays, gender);
            if (fit == null) {
                lastReason = "没有收得下该患者（" + age + "岁）的空闲病区";
                return null;
            }
            ward = fit;
            preferBedId = 0;
        }
        long wardId = ward.path("wardId").asLong();
        long deptId = ward.path("deptId").asLong();
        // 主要诊断按病区所属科室取，并且与患者年龄/性别相容
        WardDiagnosis.Case diag = WardDiagnosis.pick(ward.path("deptName").asText(""),
                ward.path("wardName").asText(""), ageDays, gender);
        JsonNode freeBed = null;
        if (preferBedId > 0) {
            CallResult one = http.get("/patient/inpatient/bed/list?wardId=" + wardId, doctor.token());
            if (one.bizCode() == 200) {
                for (JsonNode b : one.data()) {
                    if (b.path("bedId").asLong() == preferBedId && b.path("bedStatus").asInt(0) == BED_FREE) {
                        freeBed = b;
                        break;
                    }
                }
            }
        }
        if (freeBed == null) {
            freeBed = freeBedIn(doctor, wardId);
        }
        if (freeBed == null) {
            lastReason = "病区 " + wardId + " 没有空闲床位";
            return null;
        }
        long patientId = 0;
        CallResult admitted = null;
        if (visit != null && visit.error == null && visit.patientId > 0) {
            patientId = visit.patientId;
        }
        Set<Long> tried = new HashSet<>(inHospitalPatients(doctor));
        for (int i = 0; i < 4; i++) {
            if (patientId <= 0) {
                patientId = pickPatient(doctor, tried);
            }
            if (patientId <= 0) {
                break;
            }
            tried.add(patientId);
            Placement candidate = new Placement();
            candidate.patientId = patientId;
            candidate.wardId = wardId;
            candidate.bedId = freeBed.path("bedId").asLong();
            candidate.deptId = deptId;
            candidate.diagnosisName = diag.name();
            candidate.diagnosisCode = diag.icd();
            candidate.admitTime = LocalDateTime.now().minusDays(3).withHour(6).withMinute(0).withSecond(0).withNano(0);
            admitted = admit(doctor, patientId, candidate);
            if (admitted.bizCode() == 200) {
                break;
            }
            lastReason = "入院办理失败 " + admitted.bizCode() + " " + admitted.message()
                    + " inHosp=" + tried.size() + " tried=" + i;
            patientId = 0;
        }
        if (patientId <= 0 || admitted == null || admitted.bizCode() != 200) {
            if (lastReason.isEmpty()) {
                lastReason = "患者列表里没有可用患者";
            }
            return null;
        }
        Placement p = new Placement();
        p.patientId = patientId;
        p.wardId = wardId;
        p.bedId = freeBed.path("bedId").asLong();
        p.deptId = deptId;
        p.diagnosisName = diag.name();
        p.diagnosisCode = diag.icd();
        p.wardName = ward.path("wardName").asText("");
        p.bedNo = freeBed.path("bedNo").asText("");
        p.admitTime = LocalDateTime.now().minusMinutes(1);
        p.admissionId = parseLong(admitted.data().asText("0"));
        return p.admissionId > 0 ? p : null;
    }

    /**
     * 患者档案是按岗位的「最近就诊科室」收口的，医生岗位只看本科室，门诊量少时直接是 0 条。
     * 这里用管理岗的视角取人（只取 id，不落任何业务动作），拿不到再退回医生自己。
     */
    /**
     * 住院动作要用住院科室的医生岗位：门诊医生所在的科室没有病区与在院患者，
     * 拿他们的岗位去查病区/在院列表都是空的。respdoc 是呼吸内科住院医生。
     */
    private RoleSession doc() {
        RoleSession rd = pool.one("respdoc");
        return rd != null ? rd : pool.one("doctor");
    }

    /** 已在院的患者不能重复办理入院，取候选时先排除，省得每次靠接口报错兜。 */
    private Set<Long> inHospitalPatients(RoleSession doctor) {
        Set<Long> ids = new HashSet<>();
        // listPage 只有 GET（InpatientController 是 @GetMapping），用 POST 会 405 且静默返回空集
        CallResult r = http.get("/patient/inpatient/listPage?pageNum=1&pageSize=200", doctor.token());
        if (r.bizCode() != 200) {
            return ids;
        }
        for (JsonNode n : r.data().path("records")) {
            if (n.path("admitStatus").asInt(ADMIT_IN_HOSPITAL) != ADMIT_IN_HOSPITAL) {
                continue;
            }
            long id = n.path("patientId").asLong();
            if (id > 0) {
                ids.add(id);
            }
        }
        return ids;
    }

    private long pickPatient(RoleSession doctor, Set<Long> exclude) {
        for (String role : new String[]{"admin", "cashier", "doctor"}) {
            RoleSession rs = "doctor".equals(role) ? doctor : pool.one(role);
            if (rs == null) {
                continue;
            }
            ObjectNode q = http.mapper().createObjectNode();
            q.put("pageNum", 1);
            q.put("pageSize", 30);
            CallResult r = http.post("/patient/listPage", rs.token(), q.toString());
            if (r.bizCode() != 200) {
                lastReason = "患者列表取不到（" + r.bizCode() + " " + r.message() + "）";
                continue;
            }
            for (JsonNode n : r.data().path("records")) {
                long id = n.path("id").asLong();
                if (id > 0 && !exclude.contains(id)) {
                    return id;
                }
            }
            lastReason = "患者列表(" + role + ") total=" + r.data().path("total").asLong()
                    + " records=" + r.data().path("records").size();
        }
        return 0;
    }

    private CallResult admit(RoleSession doctor, long patientId, Placement p) {
        ObjectNode body = http.mapper().createObjectNode();
        body.put("patientId", patientId);
        body.put("wardId", p.wardId);
        body.put("bedId", p.bedId);
        body.put("deptId", p.deptId);
        body.put("admitDoctorId", doctor.employeeId());
        body.put("admitTime", p.admitTime.format(TS));
        body.put("admitWay", 1);
        body.put("admitDiagnosisName", p.diagnosisName);
        body.put("admitDiagnosisCode", p.diagnosisCode);
        body.put("diagnosis", p.diagnosisName);
        return http.post("/patient/inpatient/admit", doctor.token(), body.toString());
    }

    private String settle(Placement p) {
        RoleSession cashier = pool.one("cashier");
        if (cashier == null) {
            return "缺收费员账号，无法结算";
        }
        ObjectNode body = http.mapper().createObjectNode();
        body.put("admissionId", p.admissionId);
        body.put("settleMode", 1);
        body.put("remark", "边角用例：出院前结算");
        CallResult r = http.post("/charge/inpatient/account/settlement/settle", cashier.token(), body.toString());
        if (r.bizCode() == 200) {
            return null;
        }
        // 这次住院没有任何记账行（没开医嘱/没做治疗）时结算接口会说「没有待结算的费用」，
        // 这不是失败，出院闸门只看「有没有结算记录」这件事本身。
        if (contains(r.message(), "没有待结算的费用")) {
            return null;
        }
        return "住院结算失败：" + r.message();
    }

    private ObjectNode dischargeBody(Placement p, LocalDateTime time) {
        ObjectNode body = http.mapper().createObjectNode();
        body.put("admissionId", p.admissionId);
        body.put("dischargeTime", time.format(TS));
        body.put("dischargeDoctorId", doc().employeeId());
        body.put("dischargeWay", 1);
        body.put("deathFlag", 0);
        body.put("dischargeDiagnosis", WardDiagnosis.dischargeName(p.diagnosisName));
        return body;
    }

    private void settleAndDischarge(Placement p) {
        if (p == null || p.admissionId <= 0 || p.disposed) {
            return;
        }
        RoleSession doctor = doc();
        if (doctor == null) {
            return;
        }
        // 出院现在要过评估门闩：先把「出院前 3 天体温 + 已签评估单」补齐，再结算、再出院
        seedAssessment(doctor, p);
        settle(p);
        http.post("/patient/inpatient/discharge", doctor.token(),
                dischargeBody(p, LocalDateTime.now()).toString());
        p.disposed = true;
    }

    /**
     * 边角用例的出院前证据。HIS 的出院闸门要求有已签评估单，评估里的体温项要连续 3 天正常，
     * 所以边角患者统一按「3 天前入院」造，出院前 3 个自然日各补一条 36.8℃ 的三测记录。
     * 系统取不到数的人工项（疗程、影像等）按医生临床确认处理，这是仿真在扮演医生，不是 HIS 在判。
     */
    private void seedAssessment(RoleSession doctor, Placement p) {
        RoleSession nurse = pool.one("nurse");
        if (nurse != null) {
            for (int i = 3; i >= 1; i--) {
                LocalDateTime at = LocalDateTime.now().minusDays(i)
                        .withHour(8).withMinute(0).withSecond(0).withNano(0);
                ObjectNode body = http.mapper().createObjectNode();
                body.put("admissionId", p.admissionId);
                body.put("nursingType", 1);
                body.put("measureTime", at.format(ISO));
                body.put("shift", 1);
                body.put("temperature", 36.8);
                body.put("pulse", 78);
                body.put("respiration", 18);
                body.put("systolicPressure", 118);
                body.put("diastolicPressure", 76);
                body.put("spo2", 98);
                body.put("remark", "边角用例：出院前体温");
                http.post("/patient/inpatient/nursing/save", nurse.token(), body.toString());
            }
        }
        CallResult draft = http.post("/patient/inpatient/discharge/assessment/draft?admissionId=" + p.admissionId,
                doctor.token(), "{}");
        if (draft.bizCode() != 200) {
            lastReason = "评估草稿取不到：" + draft.message();
            return;
        }
        ArrayNode items = http.mapper().createArrayNode();
        boolean allMet = true;
        for (JsonNode it : draft.data().path("items")) {
            ObjectNode copy = it.deepCopy();
            if (!copy.has("met") || copy.path("met").isNull()) {
                copy.put("met", true);
                copy.put("evidence", copy.path("evidence").asText("") + "；医生临床确认");
            }
            if (copy.path("isRequired").asInt(0) == 1 && !copy.path("met").asBoolean(false)) {
                allMet = false;
            }
            items.add(copy);
        }
        if (!allMet) {
            lastReason = "评估必需项未达标";
            return;
        }
        ObjectNode save = http.mapper().createObjectNode();
        save.put("admissionId", p.admissionId);
        save.put("conclusion", 1);
        save.put("conclusionNote", "边角用例：符合出院标准");
        save.put("itemsJson", items.toString());
        save.put("signature", "SIM-EDGE-" + doctor.realName());
        http.post("/patient/inpatient/discharge/assessment/save", doctor.token(), save.toString());
    }

    private boolean isBedFree(RoleSession doctor, long wardId, long bedId) {
        CallResult r = http.get("/patient/inpatient/bed/list?wardId=" + wardId + "&bedStatus=" + BED_FREE,
                doctor.token());
        if (r.bizCode() != 200) {
            return false;
        }
        for (JsonNode b : r.data()) {
            if (b.path("bedId").asLong() == bedId) {
                return b.path("bedStatus").asInt(0) == BED_FREE;
            }
        }
        return false;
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

    private static boolean contains(String text, String part) {
        return text != null && text.contains(part);
    }

    private static long parseLong(String v) {
        try {
            return Long.parseLong(v);
        } catch (Exception e) {
            return 0;
        }
    }
}
