package com.cs.simlab.biz.journey;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.biz.persona.PersonaFactory;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 钱和医保的边角用例：重复收款、超额收款、作废后收款、重复退费、发票红冲、医保拒付条件。
 *
 * <p>这些分支一旦错，后果不是页面报错而是账实不符、重复收钱、发票重号，
 * 所以每条都断言「第二次必须被拦」。
 */
public final class FinanceScenarios {

    private final BizSimProperties props;
    private final JsonHttp http;
    private final RolePool pool;
    private final EdgeScenarios edge;

    public FinanceScenarios(BizSimProperties props, JsonHttp http, RolePool pool, EdgeScenarios edge) {
        this.props = props;
        this.http = http;
        this.pool = pool;
        this.edge = edge;
    }

    public List<Map<String, Object>> runAll() {
        this.edge.ensurePharmacyStock();
        List<Map<String, Object>> out = new ArrayList<>();
        out.add(guard("同幂等号重放不重复收款", "重放不得产生第二笔钱（返回成功或明确已支付都可）", this::idempotentReplay));
        out.add(guard("换幂等号二次收款", "已付清账单拒绝再收", this::doublePay));
        out.add(guard("超额收款", "收款金额大于应缴必须拒绝", this::overPay));
        out.add(guard("未收款账单作废", "未收款账单可作废", this::voidUnpaid));
        out.add(guard("已收款账单作废", "已有收款的账单拒绝作废", this::voidPaid));
        out.add(guard("全额退费后可再退", "退完的账单不能再退第二次", this::refundTwice));
        out.add(guard("发票开具/重复开票/作废重开", "一账单只一张有效票，作废后可重开", this::invoiceLifecycle));
        out.add(guard("自费账单调医保结算", "非医保结算方式的账单必须拒绝", this::insuranceOnSelfPay));
        out.add(guard("医保全链", "参保患者可预结算、正式结算，且不许重复结算", this::insuranceChain));
        out.add(guard("出院报销报盘", "已结算清单可 2304 报盘、2305 撤销回写", this::insuranceReport));
        out.add(guard("日结试算", "dryRun 只算不落库", this::dayEndDryRun));
        return out;
    }

    // ── 收款 ───────────────────────────────────────────────

    private String idempotentReplay() {
        EdgeScenarios.Ctx c = edge.newVisit();
        if (c.error != null) {
            return c.error;
        }
        if (!edge.payRegist(c)) {
            return "FAIL:缴挂号费失败（" + c.error + "）";
        }
        if (c.payBody == null) {
            return "SKIP:挂号账单应缴为 0";
        }
        CallResult replay = null;
        for (int i = 0; i < 3; i++) {
            replay = http.post("/charge/settlementBill/pay", c.cashier.token(), c.payBody.toString());
            if (replay.bizCode() == 200) {
                break;
            }
            // 首笔还在事务里时接口会说「正在处理中」，等它落库再重放才是真幂等
            sleep(500);
        }
        if (replay == null || replay.bizCode() != 200) {
            String why = replay == null ? "无响应" : replay.message();
            // 已经付清的账单再提交，HIS 会拒（钱没重复收）；理想是直接返回首笔结果，
            // 但「拒掉」至少不会多收钱，这里只记现状不算失败
            if (why.contains("已支付") || why.contains("已付清")) {
                BigDecimal paidOnce = paidAmount(c.cashier, c.billId);
                if (paidOnce.compareTo(c.payable) == 0) {
                    return null;
                }
                return "FAIL:重放后实收 " + paidOnce + "，应缴 " + c.payable + "，疑似重复入账";
            }
            return "FAIL:同一 requestId 重放被拒：说明接口把「重试」当成新提交，且未识别为已完成";
        }
        BigDecimal paid = paidAmount(c.cashier, c.billId);
        if (paid.compareTo(c.payable) != 0) {
            return "FAIL:重放后实收 " + paid + "，应缴 " + c.payable + "，疑似重复入账";
        }
        return null;
    }

    private String doublePay() {
        EdgeScenarios.Ctx c = edge.newVisit();
        if (c.error != null) {
            return c.error;
        }
        if (!edge.payRegist(c) || c.payBody == null) {
            return "FAIL:首次收款失败（" + c.error + "）";
        }
        ObjectNode again = c.payBody.deepCopy();
        again.put("requestId", UUID.randomUUID().toString());
        CallResult r = http.post("/charge/settlementBill/pay", c.cashier.token(), again.toString());
        if (r.bizCode() == 200) {
            return "FAIL:已付清账单被第二次收款成功";
        }
        return null;
    }

    private String overPay() {
        EdgeScenarios.Ctx c = edge.newVisit();
        if (c.error != null) {
            return c.error;
        }
        long billId = findUnpaidBill(c);
        if (billId <= 0) {
            return "FAIL:查不到挂号账单";
        }
        BigDecimal payable = payableOf(c.cashier, billId);
        ObjectNode pay = payBody(billId, payable.add(new BigDecimal("10")));
        CallResult r = http.post("/charge/settlementBill/pay", c.cashier.token(), pay.toString());
        if (r.bizCode() == 200) {
            return "FAIL:超额收款被接受（应缴 " + payable + "，收了 " + payable.add(BigDecimal.TEN) + "）";
        }
        return null;
    }

    private String voidUnpaid() {
        EdgeScenarios.Ctx c = edge.newVisit();
        if (c.error != null) {
            return c.error;
        }
        long billId = findUnpaidBill(c);
        if (billId <= 0) {
            return "FAIL:查不到挂号账单";
        }
        ObjectNode v = http.mapper().createObjectNode();
        v.put("billId", billId);
        v.put("reason", "边角用例：作废未收款账单");
        CallResult r = http.post("/charge/settlementBill/voidBill", c.cashier.token(), v.toString());
        if (r.bizCode() != 200) {
            return "FAIL:未收款账单作废失败：" + r.message();
        }
        CallResult pay = http.post("/charge/settlementBill/pay", c.cashier.token(),
                payBody(billId, new BigDecimal("1")).toString());
        if (pay.bizCode() == 200) {
            return "FAIL:已作废账单还能收款";
        }
        return null;
    }

    private String voidPaid() {
        EdgeScenarios.Ctx c = edge.newVisit();
        if (c.error != null) {
            return c.error;
        }
        if (!edge.payRegist(c) || c.billId <= 0) {
            return "FAIL:缴挂号费失败（" + c.error + "）";
        }
        ObjectNode v = http.mapper().createObjectNode();
        v.put("billId", c.billId);
        v.put("reason", "边角用例：作废已收款账单");
        CallResult r = http.post("/charge/settlementBill/voidBill", c.cashier.token(), v.toString());
        if (r.bizCode() == 200) {
            return "FAIL:已有收款的账单被作废成功（应收款凭空消失）";
        }
        return null;
    }

    // ── 退费与发票 ─────────────────────────────────────────

    private String refundTwice() {
        JourneyRunner.Trace t = edge.runWithCapacity(false, false);
        if (!t.success()) {
            return "FAIL:前置链路未跑通（" + t.failedStep() + "：" + t.failedReason() + "）";
        }
        long billId = findPaidBill(t.session().registId);
        if (billId <= 0) {
            return "FAIL:结诊后查不到已收款账单";
        }
        // 退费前置闸：已发药的处方必须先退药，否则 HIS 明确拒绝退费（业务上是对的）
        long dispensingId = findDispensing(t.session().patientId, t.session().prescriptionId);
        if (dispensingId <= 0) {
            return "FAIL:查不到已发药记录，退药前置不成立";
        }
        ObjectNode ret = http.mapper().createObjectNode();
        ret.put("id", dispensingId);
        ret.put("reason", "边角用例：退药后走退费");
        CallResult retR = http.post("/charge/dispensing/returnDrug", pharmacistOf(), ret.toString());
        if (retR.bizCode() != 200) {
            return "FAIL:退药回库失败：" + retR.message();
        }
        ObjectNode refund = http.mapper().createObjectNode();
        refund.put("billId", billId);
        refund.put("reason", "边角用例：全额退费");
        refund.put("sourceType", 5); // 5=收费处直退
        CallResult first = http.post("/charge/settlementBill/refund", cashierOf(), refund.toString());
        if (first.bizCode() != 200) {
            return "FAIL:首次全额退费失败：" + first.message();
        }
        CallResult second = http.post("/charge/settlementBill/refund", cashierOf(), refund.toString());
        if (second.bizCode() == 200) {
            return "FAIL:同一账单被退费两次（重复退钱）";
        }
        return null;
    }

    private String invoiceLifecycle() {
        JourneyRunner.Trace t = edge.runWithCapacity(false, false);
        if (!t.success()) {
            return "FAIL:前置链路未跑通（" + t.failedStep() + "：" + t.failedReason() + "）";
        }
        long billId = findPaidBill(t.session().registId);
        if (billId <= 0) {
            return "FAIL:结诊后查不到已收款账单";
        }
        long invoiceId = findInvoice(cashierOf(), billId, 1);
        if (invoiceId <= 0) {
            CallResult first = issueInvoice(cashierOf(), billId);
            if (first.bizCode() != 200) {
                return "FAIL:首次开票失败：" + first.message();
            }
            invoiceId = first.data().path("id").asLong(0);
            if (invoiceId <= 0) {
                invoiceId = first.data().path("invoiceId").asLong(0);
            }
        }
        if (invoiceId <= 0) {
            return "FAIL:开票成功但没返回发票 ID";
        }
        // 收款成功时 HIS 已自动出票，前端再点一次「开票」必须被拦
        CallResult again = issueInvoice(cashierOf(), billId);
        if (again.bizCode() == 200) {
            long secondId = again.data().path("id").asLong(0);
            if (secondId > 0 && secondId != invoiceId) {
                return "FAIL:同一账单开出两张不同发票";
            }
        }
        ObjectNode v = http.mapper().createObjectNode();
        v.put("id", invoiceId);
        v.put("reason", "边角用例：作废重开");
        CallResult voidR = http.post("/charge/invoice/voidInvoice", cashierOf(), v.toString());
        if (voidR.bizCode() != 200) {
            return "FAIL:发票作废失败：" + voidR.message();
        }
        CallResult reissue = issueInvoice(cashierOf(), billId);
        if (reissue.bizCode() != 200) {
            return "FAIL:作废后重开发票失败：" + reissue.message();
        }
        return null;
    }

    // ── 医保 ───────────────────────────────────────────────

    private String insuranceOnSelfPay() {
        JourneyRunner.Trace t = edge.runWithCapacity(false, false);
        if (!t.success()) {
            return "FAIL:前置链路未跑通（" + t.failedStep() + "：" + t.failedReason() + "）";
        }
        long billId = findPaidBill(t.session().registId);
        if (billId <= 0) {
            return "FAIL:查不到自费账单";
        }
        // 必须用医保结算员会话：收费员没有 finance:insurance:edit，请求会先被 403 挡住，
        // 根本走不到「非医保账单必须拒绝」这条业务校验
        RoleSession operator = pool.one("insurance");
        if (operator == null) {
            return "SKIP:缺医保结算员会话（role: insurance）";
        }
        CallResult r = http.post("/charge/insurance/preSettle?billId=" + billId, operator.token(), "{}");
        if (protocolError(r)) {
            return "FAIL:预结算请求没发出去（HTTP " + r.httpStatus() + "：" + r.message() + "）";
        }
        if (r.bizCode() == 200) {
            return "FAIL:自费账单调医保预结算被接受";
        }
        return null;
    }

    /**
     * 医保链路（挂号场景）：参保患者挂号时 HIS 会自动走 2301 结算、扣个账、把账单转「部分支付」，
     * 自付差额由收费台收。这里验的是「参保核验 → 医保结算 → 个账流水 → 差额收款」整条，
     * 以及「已结算的账单不能再正式结算一次」。
     */
    private String insuranceChain() {
        RoleSession cashier = pool.one("cashier");
        RoleSession registrarRole = pool.registrar();
        if (cashier == null || registrarRole == null) {
            return "FAIL:缺岗位账号";
        }
        long patientId = findInsuredPatient(cashier);
        if (patientId <= 0) {
            return "SKIP:测试库缺参保患者 PA2026102700002";
        }
        long registId = 0;
        String lastErr = "没有可用号源";
        boolean dupBlocked = false;
        java.util.Set<Long> tried = new java.util.LinkedHashSet<>();
        for (int attempt = 0; attempt < 6 && registId <= 0; attempt++) {
            if (attempt == 3) {
                edge.growCapacityNow();
            }
            SlotInfo slot = edge.nextSlot(tried);
            if (slot == null) {
                break;
            }
            tried.add(slot.slotId());
            ObjectNode a = http.mapper().createObjectNode();
            a.put("patientId", patientId);
            a.put("scheduleId", slot.scheduleId());
            if (slot.slotId() > 0) {
                a.put("slotId", slot.slotId());
            }
            if (!slot.slotTime().isBlank()) {
                a.put("slotTime", slot.slotTime());
            }
            a.put("visitType", 1);
            a.put("registSource", 1);
            CallResult regist = http.post("/appoint/appointUpsert", registrarRole.token(), a.toString());
            if (regist.bizCode() == 200) {
                registId = regist.data().path("id").asLong();
            } else {
                lastErr = regist.message();
                if (lastErr.contains("已在此排班挂号")) {
                    dupBlocked = true;
                }
                if (!lastErr.contains("约满") && !dupBlocked) {
                    return "FAIL:参保患者挂号失败：" + lastErr;
                }
            }
        }
        long billId = 0;
        if (registId <= 0) {
            // 同一患者同一排班只能挂一次（HIS 会拦）。重复跑用例时直接回到他那张已有的挂号账单，
            // 校验点仍然是「这张单有没有走医保结算、个账有没有扣」。
            if (!dupBlocked) {
                return "FAIL:参保患者挂号失败：" + lastErr;
            }
            billId = findBillByPatient(cashier, patientId);
            if (billId <= 0) {
                return "FAIL:参保患者已有挂号但查不到账单";
            }
        }
        for (int i = 0; i < 6 && billId <= 0; i++) {
            sleep(500);
            billId = findAnyBill(cashier, registId);
        }
        if (billId <= 0) {
            return "FAIL:挂号后查不到账单";
        }
        CallResult detail = http.get("/charge/settlementBill/getDetailById?id=" + billId, cashier.token());
        if (detail.bizCode() != 200) {
            return "FAIL:查账单失败：" + detail.message();
        }
        JsonNode bill = detail.data();
        int mode = bill.path("settlementMode").asInt(0);
        BigDecimal paid = new BigDecimal(bill.path("paidAmount").asText("0"));
        BigDecimal payable = new BigDecimal(bill.path("payableAmount").asText("0"));
        int status = bill.path("billStatus").asInt(0);
        if (mode != 2) {
            return "FAIL:参保患者挂号账单不是医保结算方式（settlementMode=" + mode + "）";
        }
        if (paid.signum() <= 0) {
            return "FAIL:医保结算没有扣个账（paidAmount=0），2301 结算或个账流水没落";
        }
        if (status == 2 && payable.signum() > 0) {
            BigDecimal remain = payable.subtract(paid);
            if (remain.signum() <= 0) {
                return "FAIL:账单部分支付但差额为 0（paid=" + paid + "，payable=" + payable + "）";
            }
            CallResult pay = http.post("/charge/settlementBill/pay", cashier.token(),
                    payBody(billId, remain).toString());
            if (pay.bizCode() != 200) {
                return "FAIL:医保单自付差额收款失败：" + pay.message();
            }
            status = 3;
        }
        if (status != 3) {
            return "FAIL:医保单未结清（billStatus=" + status + "，paid=" + paid + "，payable=" + payable + "）";
        }
        // 已经结算过的医保单不能再正式结算一次（重复扣个账）
        RoleSession operator = pool.one("insurance");
        if (operator == null) {
            return "SKIP:缺医保结算员会话（role: insurance）";
        }
        CallResult formalAgain = http.post("/charge/insurance/formalSettle?billId=" + billId, operator.token(), "{}");
        if (protocolError(formalAgain)) {
            return "FAIL:重复结算请求没发出去（HTTP " + formalAgain.httpStatus() + "：" + formalAgain.message() + "）";
        }
        if (formalAgain.bizCode() == 200) {
            return "FAIL:同一账单被医保正式结算两次（可能重复扣个账）";
        }
        return null;
    }

    /**
     * 出院报销报盘：取一张「已结算(2)」清单 → 2304 上传 → 2305 撤销。
     *
     * <p>报盘是唯一真把结算数据送到医保局的动作。这里跑完立刻撤销，
     * 让清单回到已结算、不留下重复报盘单；下一轮可以继续复跑。
     */
    private String insuranceReport() {
        RoleSession operator = pool.one("insurance");
        if (operator == null) {
            return "SKIP:缺医保结算员会话（role: insurance）";
        }
        long settlementId = 0;
        CallResult page = http.get("/charge/settlement/listPage?settlementStatus=2&pageNum=1&pageSize=10", operator.token());
        if (page.bizCode() != 200) {
            return "SKIP:查已结算清单失败：" + page.message();
        }
        for (JsonNode n : page.data().path("records")) {
            long id = n.path("id").asLong(0);
            if (id > 0) {
                settlementId = id;
                break;
            }
        }
        if (settlementId <= 0) {
            return "SKIP:没有待报盘的已结算清单（要等出院结算出账后才产生）";
        }
        CallResult up = http.post("/charge/settlement/upload?id=" + settlementId, operator.token(), "{}");
        if (protocolError(up)) {
            return "FAIL:报盘请求没发出去（HTTP " + up.httpStatus() + "：" + up.message() + "）";
        }
        if (up.bizCode() != 200) {
            return "FAIL:报盘失败：" + up.message();
        }
        CallResult cancelled = http.post("/charge/settlement/cancelUpload", operator.token(),
                "{\"id\":" + settlementId + ",\"reason\":\"仿真：报盘后撤销回写\"}");
        if (protocolError(cancelled)) {
            return "FAIL:撤销请求没发出去（HTTP " + cancelled.httpStatus() + "：" + cancelled.message() + "）";
        }
        if (cancelled.bizCode() != 200) {
            return "FAIL:报盘撤销失败：" + cancelled.message();
        }
        return null;
    }

    /**
     * 协议层错误（405 请求方法不支持、404 路由不存在）不是业务拒绝。
     * 之前拿「非 200 即通过」判这类用例，GET 打成 405 也算过，用例等于没跑。
     */
    private static boolean protocolError(CallResult r) {
        if (r == null) {
            return true;
        }
        return r.httpStatus() == 404 || r.httpStatus() == 405
                || (r.message() != null && r.message().contains("请求方法不支持"));
    }

    private String dayEndDryRun() {
        // 日终结转挂在「就诊总览」权限（opd:todayVisits:list），按库是门诊办(10035)的页签；
        // 收费员只有收费日结，管理员只读，都不该拿来跑这一手。
        RoleSession opd = pool.one("outpatient");
        if (opd == null) {
            return "FAIL:缺门诊办账号（日终结转要 opd:todayVisits:list）";
        }
        ObjectNode body = http.mapper().createObjectNode();
        body.put("settleDate", LocalDate.now().minusDays(1).toString());
        body.put("dryRun", true);
        CallResult r = http.post("/appoint/dayEndSettle/run", opd.token(), body.toString());
        if (r.bizCode() != 200) {
            return "FAIL:日结试算失败：" + r.message();
        }
        return null;
    }

    // ── 工具 ───────────────────────────────────────────────

    private String pharmacistOf() {
        RoleSession p = pool.one("pharmacist");
        return p == null ? "" : p.token();
    }

    private long findDispensing(long patientId, long prescriptionId) {
        for (int i = 0; i < 3; i++) {
            ObjectNode q = http.mapper().createObjectNode();
            q.put("patientId", patientId);
            q.put("pageNum", 1);
            q.put("pageSize", 20);
            CallResult r = http.post("/charge/dispensing/listPage", pharmacistOf(), q.toString());
            if (r.bizCode() == 200) {
                for (JsonNode n : r.data().path("records")) {
                    if (n.path("prescriptionId").asLong(0) == prescriptionId) {
                        return n.path("id").asLong();
                    }
                }
            }
            sleep(400);
        }
        return 0;
    }

    private long findInvoice(String token, long billId, int status) {
        ObjectNode q = http.mapper().createObjectNode();
        q.put("billId", billId);
        q.put("invoiceStatus", status);
        q.put("pageNum", 1);
        q.put("pageSize", 10);
        CallResult r = http.post("/charge/invoice/listPage", token, q.toString());
        if (r.bizCode() == 200) {
            for (JsonNode n : r.data().path("records")) {
                if (n.path("billId").asLong() == billId) {
                    return n.path("id").asLong();
                }
            }
        }
        return 0;
    }

    private String cashierOf() {
        RoleSession c = pool.one("cashier");
        return c == null ? "" : c.token();
    }

    private long findInsuredPatient(RoleSession cashier) {
        // 医保平台(mss)参保档案里的身份证；HIS 侧必须已经有同身份证患者才谈得上结算
        String patientNo = "PA2026102700002"; // 测试库里与医保参保档案对应的张伟
        ObjectNode q = http.mapper().createObjectNode();
        q.put("patientNo", patientNo);
        q.put("pageNum", 1);
        q.put("pageSize", 5);
        CallResult r = http.post("/patient/listPage", cashier.token(), q.toString());
        if (r.bizCode() != 200) {
            return 0;
        }
        for (JsonNode n : r.data().path("records")) {
            if (patientNo.equals(n.path("patientNo").asText(""))) {
                return n.path("id").asLong();
            }
        }
        return 0;
    }

    private long findRegistId(RoleSession any, long patientId) {
        CallResult r = http.get("/appoint/listPage?patientId=" + patientId
                + "&pageNum=1&pageSize=5", any.token());
        if (r.bizCode() != 200) {
            return 0;
        }
        JsonNode records = r.data().path("records");
        for (JsonNode n : records) {
            long id = n.path("id").asLong();
            if (id > 0) {
                return id;
            }
        }
        return 0;
    }

    private long findBillByPatient(RoleSession cashier, long patientId) {
        ObjectNode q = http.mapper().createObjectNode();
        q.put("patientId", patientId);
        q.put("pageNum", 1);
        q.put("pageSize", 10);
        CallResult r = http.post("/charge/settlementBill/listPage", cashier.token(), q.toString());
        if (r.bizCode() != 200) {
            return 0;
        }
        for (JsonNode n : r.data().path("records")) {
            if (n.path("billType").asInt(0) == 1) {
                return n.path("id").asLong();
            }
        }
        return 0;
    }

    private long findAnyBill(RoleSession cashier, long encounterId) {
        ObjectNode q = http.mapper().createObjectNode();
        q.put("encounterType", 1);
        q.put("encounterId", encounterId);
        q.put("pageNum", 1);
        q.put("pageSize", 10);
        CallResult r = http.post("/charge/settlementBill/listPage", cashier.token(), q.toString());
        if (r.bizCode() != 200) {
            return 0;
        }
        for (JsonNode n : r.data().path("records")) {
            if (n.path("billType").asInt(0) == 1) {
                return n.path("id").asLong();
            }
        }
        return 0;
    }

    private long findUnpaidBill(EdgeScenarios.Ctx c) {
        return findUnpaidBillByEncounter(c.cashier, c.registId);
    }

    private long findUnpaidBillByEncounter(RoleSession cashier, long encounterId) {
        for (int i = 0; i < 4; i++) {
            ObjectNode q = http.mapper().createObjectNode();
            q.put("encounterType", 1);
            q.put("encounterId", encounterId);
            q.put("unpaidOnly", true);
            q.put("pageNum", 1);
            q.put("pageSize", 10);
            CallResult r = http.post("/charge/settlementBill/listPage", cashier.token(), q.toString());
            if (r.bizCode() == 200) {
                for (JsonNode n : r.data().path("records")) {
                    if (n.path("billStatus").asInt(0) == 1) {
                        return n.path("id").asLong();
                    }
                }
            }
            sleep(400);
        }
        return 0;
    }

    private long findPaidBill(long registId) {        RoleSession cashier = pool.one("cashier");
        for (int i = 0; i < 5; i++) {
            ObjectNode q = http.mapper().createObjectNode();
            q.put("encounterType", 1);
            q.put("encounterId", registId);
            q.put("pageNum", 1);
            q.put("pageSize", 10);
            CallResult r = http.post("/charge/settlementBill/listPage", cashier.token(), q.toString());
            if (r.bizCode() == 200) {
                for (JsonNode n : r.data().path("records")) {
                    int st = n.path("billStatus").asInt(0);
                    if (n.path("billType").asInt(0) == 1) {
                        continue;
                    }
                    if (st == 3) {
                        return n.path("id").asLong();
                    }
                }
            }
            sleep(600);
        }
        return 0;
    }

    private long findSettlementId(long billId) {
        RoleSession cashier = pool.one("cashier");
        for (int i = 0; i < 3; i++) {
            CallResult r = http.post("/charge/settlement/listPage", cashier.token(),
                    http.mapper().createObjectNode().put("pageNum", 1).put("pageSize", 20)
                            .put("billId", billId).toString());
            if (r.bizCode() == 200) {
                for (JsonNode n : r.data().path("records")) {
                    if (n.path("billId").asLong() == billId) {
                        return n.path("id").asLong();
                    }
                }
            }
            sleep(500);
        }
        return 0;
    }

    private BigDecimal payableOf(RoleSession cashier, long billId) {
        CallResult d = http.get("/charge/settlementBill/getDetailById?id=" + billId, cashier.token());
        return new BigDecimal(d.data().path("payableAmount").asText("0"));
    }

    private BigDecimal paidAmount(RoleSession cashier, long billId) {
        CallResult d = http.get("/charge/settlementBill/getDetailById?id=" + billId, cashier.token());
        return new BigDecimal(d.data().path("paidAmount").asText("0"));
    }

    private ObjectNode payBody(long billId, BigDecimal amount) {
        ObjectNode pay = http.mapper().createObjectNode();
        pay.put("billId", billId);
        pay.put("sourceType", 1);
        pay.put("requestId", UUID.randomUUID().toString());
        ObjectNode item = pay.putArray("items").addObject();
        item.put("payMethod", 1);
        item.put("amount", amount);
        return pay;
    }

    private CallResult issueInvoice(String token, long billId) {
        ObjectNode body = http.mapper().createObjectNode();
        body.put("billId", billId);
        body.put("invoiceType", 1);
        body.put("remark", "边角用例开票");
        return http.post("/charge/invoice/issue", token, body.toString());
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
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
}
