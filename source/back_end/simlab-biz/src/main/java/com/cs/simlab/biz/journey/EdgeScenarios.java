/*
 * Decompiled with CFR 0.152.
 * 
 * Could not load the following classes:
 *  com.cs.simlab.common.http.CallResult
 *  com.cs.simlab.common.http.JsonHttp
 *  com.fasterxml.jackson.databind.JsonNode
 *  com.fasterxml.jackson.databind.node.ArrayNode
 *  com.fasterxml.jackson.databind.node.ObjectNode
 *  org.slf4j.Logger
 *  org.slf4j.LoggerFactory
 */
package com.cs.simlab.biz.journey;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.biz.journey.JourneyRunner;
import com.cs.simlab.biz.journey.MasterDataService;
import com.cs.simlab.biz.journey.RolePool;
import com.cs.simlab.biz.journey.RoleSession;
import com.cs.simlab.biz.journey.SlotInfo;
import com.cs.simlab.biz.persona.AllergyFactory;
import com.cs.simlab.biz.persona.DeptProfile;
import com.cs.simlab.biz.persona.Persona;
import com.cs.simlab.biz.persona.PersonaFactory;
import com.cs.simlab.biz.persona.Vitals;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class EdgeScenarios {
    private static final Logger log = LoggerFactory.getLogger(EdgeScenarios.class);
    private final BizSimProperties props;
    private final JsonHttp http;
    private final MasterDataService master;
    private final RolePool pool;
    private final JourneyRunner runner;

    public EdgeScenarios(BizSimProperties props, JsonHttp http, MasterDataService master, RolePool pool, JourneyRunner runner) {
        this.props = props;
        this.http = http;
        this.master = master;
        this.pool = pool;
        this.runner = runner;
    }

    public List<Map<String, Object>> runAll() {
        this.ensurePharmacyStock();
        ArrayList<Map<String, Object>> results = new ArrayList<Map<String, Object>>();
        results.add(this.guard("未缴费签到被拒", "签到被费用校验拦下", this::unpaidCheckIn));
        results.add(this.guard("重复签到", "第二次签到被拒", this::doubleCheckIn));
        results.add(this.guard("零元结诊", "无处方无申请也能结诊，不误报缴费失败", this::zeroFeeVisit));
        results.add(this.guard("未接诊就结诊", "没叫号不能直接提交病历", this::recordWithoutConsult));
        results.add(this.guard("重复发药", "同一处方第二次发药被拒", this::repeatDispense));
        results.add(this.guard("重复审方", "同一处方第二次审方被拒", this::repeatAudit));
        results.add(this.guard("挂号后退号", "未缴费挂号可退", this::cancelRegist));
        results.add(this.guard("退号释放号源", "退掉的号可以再挂给下一位", this::slotReleasedAfterCancel));
        results.add(this.guard("库存不足开方被拒", "药房无可用库存时结诊开方必须被拒，不产生处方", this::stockShortRejects));
        return results;
    }

    private String unpaidCheckIn() {
        Ctx c = this.newVisit();
        if (c.error != null) {
            return c.error;
        }
        ObjectNode body = this.http.mapper().createObjectNode();
        body.put("registId", c.registId);
        CallResult checkIn = this.http.post("/queue/checkInByRegist", c.triage.token(), body.toString());
        if (checkIn.bizCode() == 200) {
            return "FAIL:未缴费也签到成功了，费用闸失效";
        }
        return null;
    }

    private String doubleCheckIn() {
        Ctx c = this.newVisit();
        if (c.error != null) {
            return c.error;
        }
        if (!this.payRegist(c)) {
            return "FAIL:缴挂号费失败，用例前置不成立";
        }
        ObjectNode body = this.http.mapper().createObjectNode();
        body.put("registId", c.registId);
        CallResult first = this.http.post("/queue/checkInByRegist", c.triage.token(), body.toString());
        if (first.bizCode() != 200) {
            return "FAIL:首次签到失败：" + first.message();
        }
        CallResult second = this.http.post("/queue/checkInByRegist", c.triage.token(), body.toString());
        if (second.bizCode() == 200) {
            return "FAIL:重复签到未被拦截（同一次挂号签到了两次）";
        }
        return null;
    }

    private String recordWithoutConsult() {
        Ctx c = this.newVisit();
        if (c.error != null) {
            return c.error;
        }
        if (!this.payRegist(c)) {
            return "FAIL:缴挂号费失败（" + c.error + "）";
        }
        String triageError = this.checkInAndTriage(c);
        if (triageError != null) {
            return "FAIL:" + triageError;
        }
        CallResult submitted = this.http.post("/medicalRecord/recordSubmitDirect", c.doctor.token(), this.minimalRecord(c).toString());
        if (submitted.bizCode() == 200) {
            return "FAIL:未接诊就提交病历成功了，接诊闸失效";
        }
        return null;
    }

    private String repeatAudit() {
        JourneyRunner.Trace t = this.runWithCapacity(false, false);
        if (!t.success()) {
            return "FAIL:前置标准链路未跑通（" + t.failedStep() + "：" + t.failedReason() + "）";
        }
        long rxId = t.session().prescriptionId;
        RoleSession pharmacist = this.pool.one("pharmacist");
        if (rxId <= 0L || pharmacist == null) {
            return "SKIP:本次没有处方";
        }
        ObjectNode body = this.http.mapper().createObjectNode();
        body.put("prescriptionId", rxId);
        body.put("auditResult", 1);
        body.put("auditOpinion", "重复审方");
        body.put("pin", this.props.getJourney().getSignPin());
        CallResult again = this.http.post("/prescription/audit", pharmacist.token(), body.toString());
        if (again.bizCode() == 200) {
            return "FAIL:同一处方被重复审方，已发药的处方还能再审";
        }
        return null;
    }

    private String zeroFeeVisit() {
        Ctx c = this.newVisit();
        if (c.error != null) {
            return c.error;
        }
        if (!this.payRegist(c)) {
            return "FAIL:缴挂号费失败（" + c.error + "）";
        }
        String triageError = this.checkInAndTriage(c);
        if (triageError != null) {
            return "FAIL:" + triageError;
        }
        CallResult called = this.http.post("/queue/callNext", c.doctor.token(), this.http.mapper().createObjectNode().put("queueId", c.queueId).toString());
        if (called.bizCode() != 200) {
            return "FAIL:接诊失败：" + called.message();
        }
        ObjectNode rec = this.minimalRecord(c);
        CallResult submitted = this.http.post("/medicalRecord/recordSubmitDirect", c.doctor.token(), rec.toString());
        if (submitted.bizCode() != 200) {
            return "FAIL:零元结诊失败：" + submitted.message();
        }
        CallResult unpaid = this.http.post("/charge/settlementBill/listPage", c.cashier.token(), this.http.mapper().createObjectNode().put("encounterType", 1).put("encounterId", c.registId).put("unpaidOnly", true).put("pageNum", 1).put("pageSize", 10).toString());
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
        return this.master.nextSlot();
    }

    SlotInfo nextSlot(Set<Long> tried) {
        return this.master.nextSlot(tried);
    }

    void growCapacityNow() {
        this.master.growCapacityNow(this.pool.one("scheduler"), this.pool.one("outpatient"), this.pool.registrar());
    }

    JourneyRunner.Trace runWithCapacity(boolean withLab, boolean withInspection) {
        JourneyRunner.Trace t = this.runner.run(withLab, withInspection);
        if (!t.success() && t.failedReason() != null && t.failedReason().contains("约满")) {
            this.master.growCapacityNow(this.pool.one("scheduler"), this.pool.one("outpatient"), this.pool.registrar());
            t = this.runner.run(withLab, withInspection);
        }
        return t;
    }

    private String repeatDispense() {
        JourneyRunner.Trace t = this.runWithCapacity(true, false);
        if (!t.success()) {
            return "FAIL:前置标准链路未跑通（" + t.failedStep() + "：" + t.failedReason() + "）";
        }
        long rxId = t.session().prescriptionId;
        if (rxId <= 0L) {
            return "SKIP:本次没有处方";
        }
        ObjectNode body = this.http.mapper().createObjectNode();
        body.put("prescriptionId", rxId);
        CallResult again = this.http.post("/charge/dispensing/dispenseByPrescription", this.pool.one("pharmacist").token(), body.toString());
        if (again.bizCode() == 200) {
            return "FAIL:同一处方被重复发药，发药幂等失效";
        }
        return null;
    }

    private String cancelRegist() {
        Ctx c = this.newVisit();
        if (c.error != null) {
            return c.error;
        }
        ObjectNode body = this.http.mapper().createObjectNode();
        body.put("registId", c.registId);
        body.put("reason", "患者临时有事，改日再来");
        CallResult cancel = this.http.post("/appoint/cancelRegist", c.registrar.token(), body.toString());
        if (cancel.bizCode() != 200) {
            return "FAIL:未缴费挂号退号失败：" + cancel.message();
        }
        return null;
    }

    private String slotReleasedAfterCancel() {
        Ctx a = this.newVisit();
        if (a.error != null) {
            return a.error;
        }
        ObjectNode cancelBody = this.http.mapper().createObjectNode();
        cancelBody.put("registId", a.registId);
        cancelBody.put("reason", "临时取消，把号让出来");
        CallResult cancel = this.http.post("/appoint/cancelRegist", a.triage.token(), cancelBody.toString());
        if (cancel.bizCode() != 200) {
            return "FAIL:退号失败：" + cancel.message();
        }
        Ctx b = this.newVisitOn(a.slot);
        if (b.error != null) {
            return "FAIL:退号后同一号源再挂号失败（" + b.error + "）";
        }
        return null;
    }

    /** 药房无可用批次时，结诊开方必须被拒：不能"先开方、后补货"，否则等于卖空账。 */
    private String stockShortRejects() {
        RoleSession pharmacist = this.pool.one("pharmacist");
        MasterDataService.Drug drug = this.master.drug(this.pool.one("admin"));
        if (pharmacist == null || drug == null) {
            return "SKIP:缺药房岗位或药品主数据";
        }
        LocalDate today = LocalDate.now();
        ObjectNode q = this.http.mapper().createObjectNode();
        q.put("drugName", drug.name());
        q.put("stockRoom", 2);
        q.put("pageNum", 1);
        q.put("pageSize", 100);
        CallResult list = this.http.post("/pharmacy/stockListPage", pharmacist.token(), q.toString());
        if (list.bizCode() != 200) {
            return "FAIL:查药房库存失败：" + list.message();
        }
        // 只清"有效期内"的可用量：过期批次本来就不参与发药，清它等于没清
        double drained = 0.0;
        for (JsonNode n : list.data().path("records")) {
            if (n.path("drugId").asLong() != drug.id()) continue;
            String expiry = n.path("expiryDate").asText("");
            if (!expiry.isBlank() && LocalDate.parse(expiry).isBefore(today)) continue;
            double avail = n.path("availableQuantity").asDouble(0.0);
            if (!(avail > 0.0)) continue;
            ObjectNode out = this.http.mapper().createObjectNode();
            out.put("stockId", n.path("id").asLong());
            out.put("quantity", (int) avail);
            CallResult outbound = this.http.post("/pharmacy/stockOutbound", pharmacist.token(), out.toString());
            if (outbound.bizCode() != 200) {
                return "FAIL:压库存失败：" + outbound.message();
            }
            drained += avail;
        }
        if (drained <= 0.0) {
            return "SKIP:药房该药本来就没有可用量，无从验证";
        }
        try {
            JourneyRunner.Trace t = this.runWithCapacity(false, false);
            if (t.success()) {
                return "FAIL:药房可用量为 0 的门诊居然完整跑通了，开方没有卡库存";
            }
            String reason = t.failedReason() == null ? "" : t.failedReason();
            if (!t.failedStep().contains("结诊") || !reason.contains("库存不足")) {
                return "FAIL:卡在" + t.failedStep() + "而不是结诊开方（" + reason + "）";
            }
        } finally {
            // 用例自清：把药房可用量恢复到能继续开方的水平（药库调拨，不直改库存）
            this.ensurePharmacyStock();
        }
        return null;
    }

    /**
     * 药房主数据库存低于安全线就从药库调拨补货。
     *
     * <p>dev 库里维生素C片药房批次被历史处方锁满（可用 0），不补货的话后面所有门诊链路
     * 都卡在「开方库存不足」——这不是业务缺陷，是仿真环境自愈动作。
     */
    void ensurePharmacyStock() {
        RoleSession pharmacist = this.pool.one("pharmacist");
        MasterDataService.Drug drug = this.master.drug(this.pool.one("admin"));
        if (pharmacist == null || drug == null) {
            return;
        }
        double available = this.roomAvailable(pharmacist, drug, 2);
        if (available >= 10.0) {
            return;
        }
        double wh = this.roomAvailable(pharmacist, drug, 1);
        if (wh < 50.0) {
            // 药库也没货就补采购入库：仿真环境要能自己把货架填满，否则整条门诊链路起不来
            ObjectNode in = this.http.mapper().createObjectNode();
            in.put("drugId", drug.id());
            in.put("batchNo", "WH" + System.currentTimeMillis() % 100000L);
            in.put("productionDate", LocalDate.now().toString());
            in.put("expiryDate", LocalDate.now().plusYears(2L).toString());
            in.put("quantity", (int) (50.0 - wh) + 50);
            in.put("costPrice", 1);
            in.put("stockRoom", 1);
            CallResult inbound = this.http.post("/pharmacy/stockUpsert", pharmacist.token(), in.toString());
            if (inbound.bizCode() != 200) {
                return;
            }
            wh = this.roomAvailable(pharmacist, drug, 1);
        }
        if (wh <= 0.0) {
            return;
        }
        ObjectNode wq = this.http.mapper().createObjectNode();
        wq.put("drugName", drug.name());
        wq.put("stockRoom", 1);
        wq.put("pageNum", 1);
        wq.put("pageSize", 100);
        CallResult list = this.http.post("/pharmacy/stockListPage", pharmacist.token(), wq.toString());
        if (list.bizCode() != 200) {
            return;
        }
        double remain = Math.min(wh, 50.0);
        ObjectNode body = this.http.mapper().createObjectNode();
        body.put("transferType", 1);
        body.put("reason", "仿真自愈：药房低于安全线，从药库补货");
        ArrayNode items = body.putArray("items");
        for (JsonNode n : list.data().path("records")) {
            if (remain <= 0.0) {
                break;
            }
            if (n.path("drugId").asLong() != drug.id()) {
                continue;
            }
            double avail = n.path("availableQuantity").asDouble(0.0);
            if (!(avail > 0.0)) {
                continue;
            }
            double take = Math.min(avail, remain);
            ObjectNode row = items.addObject();
            row.put("stockId", n.path("id").asLong());
            row.put("applyQuantity", (int) take);
            remain -= take;
        }
        if (items.size() == 0) {
            return;
        }
        CallResult created = this.http.post("/pharmacy/drugTransfer/upsert", pharmacist.token(), body.toString());
        if (created.bizCode() != 200) {
            return;
        }
        long id = created.data().path("id").asLong();
        this.http.post("/pharmacy/drugTransfer/confirmOut", pharmacist.token(),
                this.http.mapper().createObjectNode().put("id", id).toString());
        this.http.post("/pharmacy/drugTransfer/confirmIn", pharmacist.token(),
                this.http.mapper().createObjectNode().put("id", id).toString());
    }

    private double roomAvailable(RoleSession pharmacist, MasterDataService.Drug drug, int room) {
        ObjectNode q = this.http.mapper().createObjectNode();
        q.put("drugName", drug.name());
        q.put("stockRoom", room);
        q.put("pageNum", 1);
        q.put("pageSize", 100);
        CallResult r = this.http.post("/pharmacy/stockListPage", pharmacist.token(), q.toString());
        if (r.bizCode() != 200) {
            return 0.0;
        }
        double sum = 0.0;
        for (JsonNode n : r.data().path("records")) {
            if (n.path("drugId").asLong() != drug.id()) {
                continue;
            }
            String expiry = n.path("expiryDate").asText("");
            if (!expiry.isBlank() && LocalDate.parse(expiry).isBefore(LocalDate.now())) {
                continue;
            }
            sum += n.path("availableQuantity").asDouble(0.0);
        }
        return sum;
    }

    JsonHttp http() {
        return this.http;
    }

    RolePool pool() {
        return this.pool;
    }

    MasterDataService master() {
        return this.master;
    }

    BizSimProperties props() {
        return this.props;
    }

    Ctx newVisit() {
        LinkedHashSet<Long> tried = new LinkedHashSet<Long>();
        Ctx last = null;
        for (int attempt = 0; attempt < 5; ++attempt) {
            SlotInfo slot;
            if (attempt == 4) {
                this.master.growCapacityNow(this.pool.one("scheduler"), this.pool.one("outpatient"), this.pool.registrar());
                tried.clear();
            }
            SlotInfo slotInfo = slot = attempt == 0 ? this.master.nextSlot() : this.master.nextSlot(tried);
            if (slot == null) break;
            tried.add(slot.slotId());
            last = this.newVisitOn(slot);
            if (last.error != null && last.error.contains("约满")) continue;
            return last;
        }
        if (last == null) {
            Ctx c = new Ctx();
            c.error = "FAIL:没有可用号源";
            return c;
        }
        return last;
    }

    Ctx newVisitOn(SlotInfo slot) {
        Ctx c = new Ctx();
        c.cashier = this.pool.one("cashier");
        c.registrar = this.pool.registrar();
        c.triage = this.pool.triageFor(slot.deptId());
        if (c.triage == null) {
            c.error = "FAIL:缺分诊护士账号";
            return c;
        }
        if (c.cashier == null) {
            c.error = "FAIL:缺收费员账号";
            return c;
        }
        c.slot = slot;
        c.doctor = this.pool.doctorNamed(slot.deptId(), slot.doctorName());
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
        c.persona = PersonaFactory.forDept(c.deptName);
        c.age = DeptProfile.ageOf(c.persona.birthDate());
        c.profile = DeptProfile.of(c.deptName);
        c.allergy = AllergyFactory.of(c.persona);
        c.visit = c.profile.visit(c.persona.gender(), java.util.concurrent.ThreadLocalRandom.current());
        c.vitals = Vitals.of(c.persona.birthDate(), c.persona.gender(), c.visit.diagnosis().contains("炎")
                || c.visit.diagnosis().contains("感染"), java.util.concurrent.ThreadLocalRandom.current());
        ObjectNode p = this.http.mapper().createObjectNode();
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
        p.put("remark", PersonaFactory.SIM_PATIENT_REMARK);
        CallResult created = this.http.post("/patient/patientUpsert", c.cashier.token(), p.toString());
        if (created.bizCode() != 200) {
            c.error = "FAIL:建档失败：" + created.message();
            return c;
        }
        c.patientId = created.data().path("id").asLong();
        c.patientNo = created.data().path("patientNo").asText("");
        AllergyWriter.write(this.http, this.pool.one("nurse"), c.patientId, c.allergy);
        ObjectNode a = this.http.mapper().createObjectNode();
        a.put("patientId", c.patientId);
        a.put("scheduleId", slot.scheduleId());
        if (slot.slotId() > 0L) {
            a.put("slotId", slot.slotId());
        }
        if (!slot.slotTime().isBlank()) {
            a.put("slotTime", slot.slotTime());
        }
        a.put("visitType", 1);
        a.put("registSource", 1);
        CallResult regist = this.http.post("/appoint/appointUpsert", c.registrar.token(), a.toString());
        if (regist.bizCode() != 200) {
            c.error = "FAIL:挂号失败：" + regist.message();
            return c;
        }
        c.registId = regist.data().path("id").asLong();
        c.queueId = regist.data().path("queueId").asLong(0L);
        return c;
    }

    boolean payRegist(Ctx c) {
        long billId = 0L;
        for (int i = 0; i < 4 && billId <= 0L; ++i) {
            CallResult unpaid = this.http.post("/charge/settlementBill/listPage", c.cashier.token(), this.http.mapper().createObjectNode().put("encounterType", 1).put("encounterId", c.registId).put("unpaidOnly", true).put("pageNum", 1).put("pageSize", 10).toString());
            if (unpaid.bizCode() == 200) {
                for (JsonNode n : unpaid.data().path("records")) {
                    int st = n.path("billStatus").asInt(0);
                    if (st != 1 && st != 2) continue;
                    billId = n.path("id").asLong();
                    break;
                }
            }
            if (billId > 0L) continue;
            EdgeScenarios.sleep(400L);
        }
        if (billId <= 0L) {
            c.error = "查不到挂号账单";
            return false;
        }
        CallResult detail = this.http.get("/charge/settlementBill/getDetailById?id=" + billId, c.cashier.token());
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
        ObjectNode pay = this.http.mapper().createObjectNode();
        pay.put("billId", billId);
        pay.put("sourceType", 1);
        pay.put("requestId", UUID.randomUUID().toString());
        ObjectNode item = pay.putArray("items").addObject();
        item.put("payMethod", 1);
        item.put("amount", payable);
        c.payBody = pay;
        CallResult paid = this.http.post("/charge/settlementBill/pay", c.cashier.token(), pay.toString());
        if (paid.bizCode() != 200) {
            c.error = "收款失败：" + paid.message();
            return false;
        }
        return true;
    }

    String checkInAndTriage(Ctx c) {
        ObjectNode body = this.http.mapper().createObjectNode();
        body.put("registId", c.registId);
        CallResult checkIn = this.http.post("/queue/checkInByRegist", c.triage.token(), body.toString());
        if (checkIn.bizCode() != 200) {
            return "签到失败：" + checkIn.message();
        }
        if (c.queueId <= 0L) {
            c.queueId = this.resolveQueueId(c);
        }
        if (c.queueId <= 0L) {
            return "签到后查不到排队号";
        }
        ObjectNode t = this.http.mapper().createObjectNode();
        t.put("queueId", c.queueId);
        t.put("temperature", Double.parseDouble(c.vitals.temperature()));
        t.put("pulse", c.vitals.pulse());
        t.put("respiration", c.vitals.respiration());
        t.put("systolicBp", c.vitals.systolic());
        t.put("diastolicBp", c.vitals.diastolic());
        t.put("spo2", 98);
        t.put("height", c.vitals.height());
        t.put("weight", c.vitals.weight());
        t.put("painScore", 0);
        t.put("chiefComplaint", c.visit.chief());
        CallResult tri = this.http.post("/queue/triage/save", c.triage.token(), t.toString());
        return tri.bizCode() == 200 ? null : "分诊失败：" + tri.message();
    }

    long resolveQueueId(Ctx c) {
        for (int attempt = 0; attempt < 3; ++attempt) {
            for (int page = 1; page <= 5; ++page) {
                String path = "/queue/listPage?deptId=" + c.deptId + "&visitDate=" + String.valueOf(LocalDate.now()) + "&pageNum=" + page + "&pageSize=200&registTypes=1,2,3,4&doctorId=" + c.doctorId;
                CallResult r = this.http.get(path, c.triage.token());
                if (r.bizCode() != 200) {
                    return 0L;
                }
                JsonNode rows = r.data().path("records");
                if (rows.size() == 0) break;
                for (JsonNode n : rows) {
                    if (n.path("registId").asLong() != c.registId) continue;
                    return n.path("id").asLong();
                }
            }
            EdgeScenarios.sleep(800L);
        }
        return 0L;
    }

    ObjectNode recordWithDrug(Ctx c, MasterDataService.Drug drug, BigDecimal quantity) {
        ObjectNode b = this.minimalRecord(c);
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
        ObjectNode b = this.http.mapper().createObjectNode();
        b.put("patientId", c.patientId);
        b.put("patientNo", c.patientNo);
        b.put("patientName", c.persona.name());
        b.put("registId", c.registId);
        b.put("queueId", c.queueId);
        b.put("deptId", c.deptId);
        b.put("deptName", c.deptName);
        b.put("doctorId", c.doctorId);
        b.put("doctorName", c.doctorName);
        b.put("chiefComplaint", c.visit.chief());
        b.put("presentIllness", c.visit.present());
        b.put("allergyHistory", c.allergy == null ? "否认药物及食物过敏史" : c.allergy.text());
        b.put("pastHistory", c.profile.pastHistory(c.age));
        b.put("personalHistory", c.profile.personalHistory(c.age));
        b.put("familyHistory", "否认家族遗传病史");
        b.put("marriageHistory", DeptProfile.marriageHistory(c.age, c.persona.maritalStatus(), c.profile.childless()));
        b.put("temperature", c.vitals.temperature());
        b.put("pulse", String.valueOf(c.vitals.pulse()));
        b.put("respiration", String.valueOf(c.vitals.respiration()));
        b.put("systolicPressure", String.valueOf(c.vitals.systolic()));
        b.put("diastolicPressure", String.valueOf(c.vitals.diastolic()));
        b.put("diagnosis", c.visit.diagnosis());
        b.put("diagnosisCode", c.visit.icd());
        b.put("diagnosisName", c.visit.diagnosis());
        b.put("treatmentPlan", c.profile.plan());
        b.put("operationType", 2);
        b.put("pin", this.props.getJourney().getSignPin());
        return b;
    }

    private Map<String, Object> guard(String name, String expected, Probe probe) {
        LinkedHashMap<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("name", name);
        m.put("expected", expected);
        try {
            long t0 = System.currentTimeMillis();
            String err = probe.run();
            m.put("pass", err == null);
            m.put("detail", err == null ? "符合预期" : err);
            m.put("costMs", System.currentTimeMillis() - t0);
        }
        catch (Exception e) {
            m.put("pass", false);
            m.put("detail", "异常：" + e.getMessage());
        }
        return m;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @FunctionalInterface
    private static interface Probe {
        public String run() throws Exception;
    }

    static final class Ctx {
        Persona persona;
        int age;
        DeptProfile profile;
        AllergyFactory.Profile allergy;
        DeptProfile.Visit visit;
        Vitals vitals;
        RoleSession cashier;
        RoleSession registrar;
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
        long billId;
        BigDecimal payable;
        ObjectNode payBody;
        String error;

        Ctx() {
        }
    }
}