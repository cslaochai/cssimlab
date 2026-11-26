package com.cs.simlab.biz.journey;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.biz.persona.Persona;
import com.cs.simlab.biz.persona.PersonaFactory;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 边角用例：主流程能跑通只说明「正常路径没坏」，真正的坑都在异常分支上。
 *
 * <p>这里每条用例都走真实接口，断言「该拦的拦住、该放的不误杀」。用例之间互不影响，
 * 每条自己造患者、自己挂号，失败不阻断后面的用例。
 */
public final class EdgeScenarios {

    private static final Logger log = LoggerFactory.getLogger(EdgeScenarios.class);

    private final BizSimProperties props;
    private final JsonHttp http;
    private final MasterDataService master;
    private final RolePool pool;
    private final JourneyRunner runner;

    public EdgeScenarios(BizSimProperties props, JsonHttp http, MasterDataService master,
                         RolePool pool, JourneyRunner runner) {
        this.props = props;
        this.http = http;
        this.master = master;
        this.pool = pool;
        this.runner = runner;
    }

    public List<Map<String, Object>> runAll() {
        List<Map<String, Object>> results = new ArrayList<>();
        results.add(guard("未缴费签到被拒", "签到被费用校验拦下", this::unpaidCheckIn));
        results.add(guard("重复签到", "第二次签到被拒", this::doubleCheckIn));
        results.add(guard("零元结诊", "无处方无申请也能结诊，不误报缴费失败", this::zeroFeeVisit));
        results.add(guard("未接诊就结诊", "没叫号不能直接提交病历", this::recordWithoutConsult));
        results.add(guard("重复发药", "同一处方第二次发药被拒", this::repeatDispense));
        results.add(guard("重复审方", "同一处方第二次审方被拒", this::repeatAudit));
        results.add(guard("挂号后退号", "未缴费挂号可退", this::cancelRegist));
        results.add(guard("退号释放号源", "退掉的号可以再挂给下一位", this::slotReleasedAfterCancel));
        results.add(guard("库存压线补货", "药房库存低于安全线时自动补货后继续", this::stockLowRestock));
        return results;
    }

    // ── 用例 ───────────────────────────────────────────────

    private String unpaidCheckIn() {
        Ctx c = newVisit();
        if (c.error != null) {
            return c.error;
        }
        ObjectNode body = http.mapper().createObjectNode();
        body.put("registId", c.registId);
        CallResult checkIn = http.post("/queue/checkInByRegist", c.triage.token(), body.toString());
        if (checkIn.bizCode() == 200) {
            return "FAIL:未缴费也签到成功了，费用闸失效";
        }
        return null;
    }

    private String doubleCheckIn() {
        Ctx c = newVisit();
        if (c.error != null) {
            return c.error;
        }
        if (!payRegist(c)) {
            return "FAIL:缴挂号费失败，用例前置不成立";
        }
        ObjectNode body = http.mapper().createObjectNode();
        body.put("registId", c.registId);
        CallResult first = http.post("/queue/checkInByRegist", c.triage.token(), body.toString());
        if (first.bizCode() != 200) {
            return "FAIL:首次签到失败：" + first.message();
        }
        CallResult second = http.post("/queue/checkInByRegist", c.triage.token(), body.toString());
        if (second.bizCode() == 200) {
            return "FAIL:重复签到未被拦截（同一次挂号签到了两次）";
        }
        return null;
    }

    /** 没叫号（未接诊）就提交病历，等于跨过接诊环节直接出病历，必须拦。 */
    private String recordWithoutConsult() {
        Ctx c = newVisit();
        if (c.error != null) {
            return c.error;
        }
        if (!payRegist(c)) {
            return "FAIL:缴挂号费失败（" + c.error + "）";
        }
        String triageError = checkInAndTriage(c);
        if (triageError != null) {
            return "FAIL:" + triageError;
        }
        CallResult submitted = http.post("/medicalRecord/recordSubmitDirect", c.doctor.token(),
                minimalRecord(c).toString());
        if (submitted.bizCode() == 200) {
            return "FAIL:未接诊就提交病历成功了，接诊闸失效";
        }
        return null;
    }

    private String repeatAudit() {
        JourneyRunner.Trace t = runWithCapacity(false, false);
        if (!t.success()) {
            return "FAIL:前置标准链路未跑通（" + t.failedStep() + "：" + t.failedReason() + "）";
        }
        long rxId = t.session().prescriptionId;
        RoleSession pharmacist = pool.one("pharmacist");
        if (rxId <= 0 || pharmacist == null) {
            return "SKIP:本次没有处方";
        }
        ObjectNode body = http.mapper().createObjectNode();
        body.put("prescriptionId", rxId);
        body.put("auditResult", 1);
        body.put("auditOpinion", "重复审方");
        body.put("pin", props.getJourney().getSignPin());
        CallResult again = http.post("/prescription/audit", pharmacist.token(), body.toString());
        if (again.bizCode() == 200) {
            return "FAIL:同一处方被重复审方，已发药的处方还能再审";
        }
        return null;
    }

    private String zeroFeeVisit() {
        Ctx c = newVisit();
        if (c.error != null) {
            return c.error;
        }
        if (!payRegist(c)) {
            return "FAIL:缴挂号费失败（" + c.error + "）";
        }
        String triageError = checkInAndTriage(c);
        if (triageError != null) {
            return "FAIL:" + triageError;
        }
        CallResult called = http.post("/queue/callNext", c.doctor.token(),
                http.mapper().createObjectNode().put("queueId", c.queueId).toString());
        if (called.bizCode() != 200) {
            return "FAIL:接诊失败：" + called.message();
        }
        ObjectNode rec = minimalRecord(c);
        CallResult submitted = http.post("/medicalRecord/recordSubmitDirect", c.doctor.token(), rec.toString());
        if (submitted.bizCode() != 200) {
            return "FAIL:零元结诊失败：" + submitted.message();
        }
        // 没有处方、没有检验检查 = 不该出账；查未付账单应为空，且不能因此判失败
        CallResult unpaid = http.post("/charge/settlementBill/listPage", c.cashier.token(),
                http.mapper().createObjectNode()
                        .put("encounterType", 1).put("encounterId", c.registId)
                        .put("unpaidOnly", true).put("pageNum", 1).put("pageSize", 10).toString());
        if (unpaid.bizCode() != 200) {
            return "FAIL:查未付账单失败：" + unpaid.message();
        }
        int records = unpaid.data().path("records").size();
        if (records > 0) {
            return "FAIL:零元结诊仍然出账（" + records + " 张待付账单）";
        }
        return null;
    }

    SlotInfo nextSlot() {
        return master.nextSlot();
    }

    SlotInfo nextSlot(java.util.Set<Long> tried) {
        return master.nextSlot(tried);
    }

    void growCapacityNow() {
        master.growCapacityNow(pool.one("scheduler"), pool.one("outpatient"));
    }

    /**
     * 跑一次完整链路：号源被前面用例吃掉时先补能再重跑一次。
     * 这里不能用标准链路自带的节流补号（20 秒一次），一轮边角用例里要连跑三趟。
     */
    JourneyRunner.Trace runWithCapacity(boolean withLab, boolean withInspection) {
        JourneyRunner.Trace t = runner.run(PersonaFactory.next(), withLab, withInspection);
        if (!t.success() && t.failedReason() != null && t.failedReason().contains("约满")) {
            master.growCapacityNow(pool.one("scheduler"), pool.one("outpatient"));
            t = runner.run(PersonaFactory.next(), withLab, withInspection);
        }
        return t;
    }

    private String repeatDispense() {
        JourneyRunner.Trace t = runWithCapacity(true, false);
        if (!t.success()) {
            return "FAIL:前置标准链路未跑通（" + t.failedStep() + "：" + t.failedReason() + "）";
        }
        long rxId = t.session().prescriptionId;
        if (rxId <= 0) {
            return "SKIP:本次没有处方";
        }
        ObjectNode body = http.mapper().createObjectNode();
        body.put("prescriptionId", rxId);
        CallResult again = http.post("/charge/dispensing/dispenseByPrescription",
                pool.one("pharmacist").token(), body.toString());
        if (again.bizCode() == 200) {
            return "FAIL:同一处方被重复发药，发药幂等失效";
        }
        return null;
    }

    private String cancelRegist() {
        Ctx c = newVisit();
        if (c.error != null) {
            return c.error;
        }
        ObjectNode body = http.mapper().createObjectNode();
        body.put("registId", c.registId);
        body.put("reason", "患者临时有事，改日再来");
        CallResult cancel = http.post("/appoint/cancelRegist", c.triage.token(), body.toString());
        if (cancel.bizCode() != 200) {
            return "FAIL:未缴费挂号退号失败：" + cancel.message();
        }
        return null;
    }

    /** 退号要把号源退回号池：同一个时间段被退之后再挂一位，应当还能挂上。 */
    private String slotReleasedAfterCancel() {
        Ctx a = newVisit();
        if (a.error != null) {
            return a.error;
        }
        ObjectNode cancelBody = http.mapper().createObjectNode();
        cancelBody.put("registId", a.registId);
        cancelBody.put("reason", "临时取消，把号让出来");
        CallResult cancel = http.post("/appoint/cancelRegist", a.triage.token(), cancelBody.toString());
        if (cancel.bizCode() != 200) {
            return "FAIL:退号失败：" + cancel.message();
        }
        Ctx b = newVisitOn(a.slot);
        if (b.error != null) {
            return "FAIL:退号后同一号源再挂号失败（" + b.error + "）";
        }
        return null;
    }

    private String stockLowRestock() {
        RoleSession pharmacist = pool.one("pharmacist");
        MasterDataService.Drug drug = master.drug(pool.one("admin"));
        if (pharmacist == null || drug == null) {
            return "SKIP:缺药房岗位或药品主数据";
        }
        // 把药房可用库存压到 0，模拟「药房没药了」；补货动作由标准链路的备药环节完成
        ObjectNode q = http.mapper().createObjectNode();
        q.put("drugName", drug.name());
        q.put("stockRoom", 2);
        q.put("pageNum", 1);
        q.put("pageSize", 100);
        CallResult list = http.post("/pharmacy/stockListPage", pharmacist.token(), q.toString());
        if (list.bizCode() != 200) {
            return "FAIL:查药房库存失败：" + list.message();
        }
        long stockId = 0;
        double available = 0;
        for (JsonNode n : list.data().path("records")) {
            if (n.path("drugId").asLong() != drug.id()) {
                continue;
            }
            stockId = n.path("id").asLong();
            available = n.path("availableQuantity").asDouble(0);
            break;
        }
        if (stockId <= 0) {
            return "SKIP:药房没有该药批次";
        }
        ObjectNode out = http.mapper().createObjectNode();
        out.put("stockId", stockId);
        out.put("quantity", Math.max(0, (int) available));
        CallResult outbound = http.post("/pharmacy/stockOutbound", pharmacist.token(), out.toString());
        if (available > 0 && outbound.bizCode() != 200) {
            return "FAIL:压库存失败：" + outbound.message();
        }
        JourneyRunner.Trace t = runWithCapacity(false, false);
        if (!t.success()) {
            return "FAIL:库存压线后链路失败（" + t.failedStep() + "：" + t.failedReason() + "）";
        }
        boolean restocked = t.steps().stream().anyMatch(st -> "药房补货".equals(st.step()) && st.ok());
        if (!restocked) {
            return "FAIL:库存已压到 0，但备药环节没有补货";
        }
        return null;
    }

    // ── 脚手架 ─────────────────────────────────────────────

    JsonHttp http() {
        return http;
    }

    RolePool pool() {
        return pool;
    }

    MasterDataService master() {
        return master;
    }

    BizSimProperties props() {
        return props;
    }

    static final class Ctx {
        Persona persona;
        RoleSession cashier;
        RoleSession triage;
        RoleSession doctor;
        long patientId;
        String patientNo;
        long registId;
        long queueId;
        long deptId;
        String deptName;
        long doctorId;
        String doctorName;
        SlotInfo slot;
        long scheduleId;
        String slotTime;
        long slotId;
        /** 挂号账单：金额、收款报文（幂等重放用）。 */
        long billId;
        java.math.BigDecimal payable;
        ObjectNode payBody;
        String error;
    }

    Ctx newVisit() {
        // 号源会被前面的用例吃掉，约满就换个号段；再不行按加号补能（和标准链路同口径）
        java.util.Set<Long> tried = new java.util.LinkedHashSet<>();
        Ctx last = null;
        for (int attempt = 0; attempt < 5; attempt++) {
            if (attempt == 4) {
                master.growCapacityNow(pool.one("scheduler"), pool.one("outpatient"));
                tried.clear();
            }
            SlotInfo slot = attempt == 0 ? master.nextSlot() : master.nextSlot(tried);
            if (slot == null) {
                break;
            }
            tried.add(slot.slotId());
            last = newVisitOn(slot);
            if (last.error == null || !last.error.contains("约满")) {
                return last;
            }
        }
        if (last == null) {
            Ctx c = new Ctx();
            c.error = "FAIL:没有可用号源";
            return c;
        }
        return last;
    }

    /** 指定号源建一次就诊（退号释放号源那条用例要复用同一号）。 */
    Ctx newVisitOn(SlotInfo slot) {
        Ctx c = new Ctx();
        c.cashier = pool.one("cashier");
        c.triage = pool.one("triage");
        if (c.triage == null) {
            c.error = "FAIL:缺分诊护士账号";
            return c;
        }
        if (c.cashier == null) {
            c.error = "FAIL:缺收费员账号";
            return c;
        }
        c.slot = slot;
        c.doctor = pool.doctorNamed(slot.deptId(), slot.doctorName());
        if (c.doctor == null) {
            c.error = "FAIL:缺号主医生会话";
            return c;
        }
        c.slotId = slot.slotId();
        c.scheduleId = slot.scheduleId();
        c.slotTime = slot.slotTime();
        c.deptId = slot.deptId();
        c.deptName = slot.deptName();
        c.doctorId = slot.doctorId();
        c.doctorName = slot.doctorName();
        c.persona = PersonaFactory.next();

        ObjectNode p = http.mapper().createObjectNode();
        p.put("patientName", c.persona.name());
        p.put("gender", c.persona.gender());
        p.put("birthDate", c.persona.birthDate().toString());
        p.put("idCard", c.persona.idCard());
        p.put("phone", c.persona.phone());
        p.put("address", c.persona.address());
        p.put("nation", c.persona.nation());
        p.put("maritalStatus", c.persona.maritalStatus());
        p.put("bloodType", c.persona.bloodType());
        p.put("occupation", c.persona.occupation());
        p.put("cardType", 1);
        CallResult created = http.post("/patient/patientUpsert", c.cashier.token(), p.toString());
        if (created.bizCode() != 200) {
            c.error = "FAIL:建档失败：" + created.message();
            return c;
        }
        c.patientId = created.data().path("id").asLong();
        c.patientNo = created.data().path("patientNo").asText("");

        ObjectNode a = http.mapper().createObjectNode();
        a.put("patientId", c.patientId);
        a.put("scheduleId", slot.scheduleId());
        if (slot.slotId() > 0) {
            a.put("slotId", slot.slotId());
        }
        if (!slot.slotTime().isBlank()) {
            a.put("slotTime", slot.slotTime());
        }
        a.put("visitType", 1);
        a.put("registSource", 1);
        CallResult regist = http.post("/appoint/appointUpsert", c.triage.token(), a.toString());
        if (regist.bizCode() != 200) {
            c.error = "FAIL:挂号失败：" + regist.message();
            return c;
        }
        c.registId = regist.data().path("id").asLong();
        c.queueId = regist.data().path("queueId").asLong(0);
        return c;
    }

    boolean payRegist(Ctx c) {
        long billId = 0;
        for (int i = 0; i < 4 && billId <= 0; i++) {
            CallResult unpaid = http.post("/charge/settlementBill/listPage", c.cashier.token(),
                    http.mapper().createObjectNode()
                            .put("encounterType", 1).put("encounterId", c.registId)
                            .put("unpaidOnly", true).put("pageNum", 1).put("pageSize", 10).toString());
            if (unpaid.bizCode() == 200) {
                for (JsonNode n : unpaid.data().path("records")) {
                    int st = n.path("billStatus").asInt(0);
                    if (st == 1 || st == 2) {
                        billId = n.path("id").asLong();
                        break;
                    }
                }
            }
            if (billId <= 0) {
                sleep(400);
            }
        }
        if (billId <= 0) {
            c.error = "查不到挂号账单";
            return false;
        }
        CallResult detail = http.get("/charge/settlementBill/getDetailById?id=" + billId, c.cashier.token());
        if (detail.bizCode() != 200) {
            c.error = "账单详情失败：" + detail.message();
            return false;
        }
        BigDecimal payable = new BigDecimal(detail.data().path("payableAmount").asText("0"));
        c.billId = billId;
        c.payable = payable;
        if (payable.signum() <= 0) {
            c.payBody = null;
            return true;
        }
        ObjectNode pay = http.mapper().createObjectNode();
        pay.put("billId", billId);
        pay.put("sourceType", 1);
        pay.put("requestId", UUID.randomUUID().toString());
        ObjectNode item = pay.putArray("items").addObject();
        item.put("payMethod", 1);
        item.put("amount", payable);
        c.payBody = pay;
        CallResult paid = http.post("/charge/settlementBill/pay", c.cashier.token(), pay.toString());
        if (paid.bizCode() != 200) {
            c.error = "收款失败：" + paid.message();
            return false;
        }
        return true;
    }

    String checkInAndTriage(Ctx c) {
        ObjectNode body = http.mapper().createObjectNode();
        body.put("registId", c.registId);
        CallResult checkIn = http.post("/queue/checkInByRegist", c.triage.token(), body.toString());
        if (checkIn.bizCode() != 200) {
            return "签到失败：" + checkIn.message();
        }
        if (c.queueId <= 0) {
            c.queueId = resolveQueueId(c);
        }
        if (c.queueId <= 0) {
            return "签到后查不到排队号";
        }
        ObjectNode t = http.mapper().createObjectNode();
        t.put("queueId", c.queueId);
        t.put("temperature", 36.5);
        t.put("pulse", 78);
        t.put("respiration", 18);
        t.put("systolicBp", 120);
        t.put("diastolicBp", 78);
        t.put("spo2", 98);
        t.put("height", 168);
        t.put("weight", 62);
        t.put("painScore", 0);
        t.put("chiefComplaint", "头晕 3 天");
        CallResult tri = http.post("/queue/triage/save", c.triage.token(), t.toString());
        return tri.bizCode() == 200 ? null : "分诊失败：" + tri.message();
    }

    long resolveQueueId(Ctx c) {
        for (int attempt = 0; attempt < 3; attempt++) {
            for (int page = 1; page <= 5; page++) {
                String path = "/queue/listPage?deptId=" + c.deptId + "&visitDate=" + java.time.LocalDate.now()
                        + "&pageNum=" + page + "&pageSize=200&registTypes=1,2,3,4&doctorId=" + c.doctorId;
                CallResult r = http.get(path, c.triage.token());
                if (r.bizCode() != 200) {
                    return 0;
                }
                JsonNode rows = r.data().path("records");
                if (rows.size() == 0) {
                    break;
                }
                for (JsonNode n : rows) {
                    if (n.path("registId").asLong() == c.registId) {
                        return n.path("id").asLong();
                    }
                }
            }
            sleep(800);
        }
        return 0;
    }

    /** 带一条处方的结诊报文：药事/收费用例都要用，别各自复制一份字段。 */
    ObjectNode recordWithDrug(Ctx c, MasterDataService.Drug drug, BigDecimal quantity) {
        ObjectNode b = minimalRecord(c);
        ArrayNode rxs = b.putArray("prescriptions");
        ObjectNode rx = rxs.addObject();
        rx.put("prescriptionType", 1);
        ArrayNode details = rx.putArray("details");
        ObjectNode dt = details.addObject();
        dt.put("drugId", drug.id());
        dt.put("drugName", drug.name());
        dt.put("specification", drug.specification());
        dt.put("unit", drug.unit());
        dt.put("singleDosage", "1 片");
        dt.put("frequency", "一日三次");
        dt.put("route", "口服");
        dt.put("quantity", quantity);
        dt.put("duration", 3);
        dt.put("remark", "饭后服");
        return b;
    }

    ObjectNode minimalRecord(Ctx c) {
        ObjectNode b = http.mapper().createObjectNode();
        b.put("patientId", c.patientId);
        b.put("patientNo", c.patientNo);
        b.put("patientName", c.persona.name());
        b.put("registId", c.registId);
        b.put("queueId", c.queueId);
        b.put("deptId", c.deptId);
        b.put("deptName", c.deptName);
        b.put("doctorId", c.doctorId);
        b.put("doctorName", c.doctorName);
        b.put("chiefComplaint", "头晕 3 天");
        b.put("presentIllness", "3 天前无明显诱因头晕，今来院");
        b.put("allergyHistory", "否认药物及食物过敏史");
        b.put("pastHistory", "否认高血压、糖尿病史");
        b.put("personalHistory", "否认吸烟饮酒史");
        b.put("familyHistory", "否认家族遗传病史");
        b.put("temperature", "36.5");
        b.put("pulse", "78");
        b.put("systolicPressure", "120");
        b.put("diastolicPressure", "78");
        b.put("diagnosis", "头晕待查");
        b.put("diagnosisCode", "R42");
        b.put("diagnosisName", "头晕");
        b.put("operationType", 2);
        b.put("pin", props.getJourney().getSignPin());
        return b;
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
        }
        return m;
    }

    @FunctionalInterface
    private interface Probe {
        String run() throws Exception;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
