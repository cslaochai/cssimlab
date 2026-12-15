package com.cs.simlab.biz.journey;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 收费域第二批边角：混合支付、行级部分退费、余额支付、收款码生命周期、欠费看板、退费申请闸门。
 *
 * <p>第一批（{@link FinanceScenarios}）打的是「重复收钱」；这一批打「钱怎么拆、怎么退一半、
 * 余额不够时会不会把账单标成已付」——这几种错法在页面上都不报红，只在日结时对不上。
 */
public final class MoneyEdgeScenarios {

    private final BizSimProperties props;
    private final JsonHttp http;
    private final RolePool pool;
    private final EdgeScenarios edge;
    private String lastSettleErr = "";

    public MoneyEdgeScenarios(BizSimProperties props, JsonHttp http, RolePool pool, EdgeScenarios edge) {
        this.props = props;
        this.http = http;
        this.pool = pool;
        this.edge = edge;
    }

    public List<Map<String, Object>> runAll() {
        this.edge.ensurePharmacyStock();
        List<Map<String, Object>> out = new ArrayList<>();
        out.add(guard("混合支付（现金+微信）", "两条流水各记各的，合计等于应缴，账单转已支付", this::mixedPay));
        out.add(guard("行级部分退费", "退一行/退一个数量不改整单已退费，剩余可继续退", this::partialRefund));
        out.add(guard("院内余额不足", "余额不够不能把账单标成已支付", this::balanceInsufficient));
        out.add(guard("收款码生命周期", "重复生成不重复占单，关闭后不能再用，账单仍可现金收", this::qrLifecycle));
        out.add(guard("欠费看板", "额度策略可读，欠费看板可查", this::arrearsBoard));
        out.add(guard("退费申请闸门", "未审批不能执行退费，作废后不可再执行", this::refundApplyGate));
        return out;
    }

    // ── 混合支付 ───────────────────────────────────────────

    private String mixedPay() {
        EdgeScenarios.Ctx c = edge.newVisit();
        if (c.error != null) {
            return c.error;
        }
        long billId = unpaidBill(c);
        if (billId <= 0) {
            return "FAIL:查不到挂号账单";
        }
        BigDecimal payable = amountOf(c, billId, "payableAmount");
        if (payable.compareTo(new BigDecimal("0.02")) < 0) {
            return "SKIP:应缴金额不足 0.02 元，拆不出两笔";
        }
        BigDecimal cash = payable.subtract(new BigDecimal("0.01"));
        if (cash.compareTo(BigDecimal.ONE) > 0) {
            cash = BigDecimal.ONE;
        }
        BigDecimal wechat = payable.subtract(cash);

        ObjectNode pay = http.mapper().createObjectNode();
        pay.put("billId", billId);
        pay.put("sourceType", 1);
        pay.put("requestId", UUID.randomUUID().toString());
        ArrayNode items = pay.putArray("items");
        items.addObject().put("payMethod", 1).put("amount", cash);
        items.addObject().put("payMethod", 2).put("amount", wechat);
        CallResult paid = http.post("/charge/settlementBill/pay", c.cashier.token(), pay.toString());
        if (paid.bizCode() != 200) {
            return "FAIL:混合支付失败：" + paid.message();
        }
        if (paid.data().size() < 2) {
            return "FAIL:混合支付只落了一条流水（" + paid.data().size() + " 条）";
        }
        CallResult detail = detail(c, billId);
        int status = detail.data().path("billStatus").asInt(0);
        BigDecimal paidAmount = new BigDecimal(detail.data().path("paidAmount").asText("0"));
        if (status != 3) {
            return "FAIL:混合支付后账单未结清（billStatus=" + status + "）";
        }
        if (paidAmount.compareTo(payable) != 0) {
            return "FAIL:已缴 " + paidAmount + " 与应缴 " + payable + " 不等";
        }
        return null;
    }

    // ── 部分退费 ───────────────────────────────────────────

    private String partialRefund() {
        EdgeScenarios.Ctx c = edge.newVisit();
        if (c.error != null) {
            return c.error;
        }
        if (!edge.payRegist(c)) {
            return "FAIL:缴挂号费失败（" + c.error + "）";
        }
        String triageError = edge.checkInAndTriage(c);
        if (triageError != null) {
            return "FAIL:" + triageError;
        }
        CallResult called = http.post("/queue/callNext", c.doctor.token(),
                http.mapper().createObjectNode().put("queueId", c.queueId).toString());
        if (called.bizCode() != 200) {
            return "FAIL:接诊失败：" + called.message();
        }
        MasterDataService.Drug drug = edge.master().drug(pool.one("admin"));
        if (drug == null) {
            return "SKIP:主数据没有可用药品";
        }
        ObjectNode rec = edge.minimalRecord(c);
        ArrayNode rxs = rec.putArray("prescriptions");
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
        dt.put("quantity", new BigDecimal("2"));
        dt.put("duration", 3);
        dt.put("remark", "饭后服");
        CallResult submitted = http.post("/medicalRecord/recordSubmitDirect", c.doctor.token(), rec.toString());
        if (submitted.bizCode() != 200) {
            return "FAIL:结诊失败：" + submitted.message();
        }
        long billId = billByType(c, 2);
        if (billId <= 0) {
            return "FAIL:诊间账单出账失败：" + lastSettleErr;
        }
        if (!payBill(c, billId, amountOf(c, billId, "payableAmount"))) {
            return "FAIL:诊间账单收款失败";
        }
        CallResult detail = detail(c, billId);
        JsonNode items = detail.data().path("items");
        long feeId = 0;
        BigDecimal quantity = BigDecimal.ZERO;
        for (JsonNode it : items) {
            BigDecimal q = new BigDecimal(it.path("quantity").asText("1"));
            if (q.compareTo(BigDecimal.ONE) > 0) {
                feeId = it.path("feeRecordId").asLong();
                quantity = q;
                break;
            }
        }
        if (feeId <= 0) {
            return "SKIP:账单单行数量都是 1，拆不出数量级部分退";
        }
        ObjectNode refund = http.mapper().createObjectNode();
        refund.put("billId", billId);
        refund.put("reason", "边角用例：部分退费");
        refund.put("sourceType", 5);
        ObjectNode line = refund.putArray("lines").addObject();
        line.put("feeId", feeId);
        line.put("quantity", BigDecimal.ONE);
        CallResult part = http.post("/charge/settlementBill/refund", c.cashier.token(), refund.toString());
        if (part.bizCode() != 200) {
            return "FAIL:数量级部分退费失败：" + part.message();
        }
        detail = detail(c, billId);
        BigDecimal refunded = new BigDecimal(detail.data().path("refundAmount").asText("0"));
        int status = detail.data().path("billStatus").asInt(0);
        if (refunded.signum() <= 0) {
            return "FAIL:部分退费后账单 refundAmount=0，红冲没落到账单上";
        }
        if (status == 5) {
            return "FAIL:只退了 1/" + quantity.stripTrailingZeros().toPlainString()
                    + " 就把整单标成已退费（剩余 " + quantity.subtract(BigDecimal.ONE) + " 无处可退）";
        }
        // 剩余数量继续退：同一行再退一次必须还允许
        refund.put("reason", "边角用例：退剩余数量");
        CallResult rest = http.post("/charge/settlementBill/refund", c.cashier.token(), refund.toString());
        if (rest.bizCode() != 200) {
            return "FAIL:剩余数量退不掉：" + rest.message();
        }
        // 退完之后再退同一行：剩余量为 0，必须被拦
        CallResult again = http.post("/charge/settlementBill/refund", c.cashier.token(), refund.toString());
        if (again.bizCode() == 200) {
            return "FAIL:已退光的记账行还能再退一次，剩余量校验失效";
        }
        return null;
    }

    // ── 余额支付 ───────────────────────────────────────────

    private String balanceInsufficient() {
        EdgeScenarios.Ctx c = edge.newVisit();
        if (c.error != null) {
            return c.error;
        }
        long billId = unpaidBill(c);
        if (billId <= 0) {
            return "FAIL:查不到挂号账单";
        }
        BigDecimal payable = amountOf(c, billId, "payableAmount");
        if (payable.signum() <= 0) {
            return "SKIP:零元账单";
        }
        ObjectNode pay = http.mapper().createObjectNode();
        pay.put("billId", billId);
        pay.put("sourceType", 1);
        pay.put("requestId", UUID.randomUUID().toString());
        ObjectNode item = pay.putArray("items").addObject();
        item.put("payMethod", 5);
        item.put("amount", payable);
        CallResult r = http.post("/charge/settlementBill/pay", c.cashier.token(), pay.toString());
        if (r.bizCode() == 200) {
            return "FAIL:院内余额为 0 也能付掉 " + payable + " 元，账户没做余额校验";
        }
        if (r.message() == null || !r.message().contains("余额")) {
            return "FAIL:余额不足的拒绝理由不可辨认：" + r.message();
        }
        CallResult detail = detail(c, billId);
        BigDecimal paid = new BigDecimal(detail.data().path("paidAmount").asText("0"));
        if (paid.signum() > 0) {
            return "FAIL:余额支付被拒后账单却记了已缴 " + paid;
        }
        return null;
    }

    // ── 收款码 ─────────────────────────────────────────────

    private String qrLifecycle() {
        EdgeScenarios.Ctx c = edge.newVisit();
        if (c.error != null) {
            return c.error;
        }
        long billId = unpaidBill(c);
        if (billId <= 0) {
            return "FAIL:查不到挂号账单";
        }
        CallResult create = http.post("/charge/qrPay/create", c.cashier.token(),
                http.mapper().createObjectNode().put("billId", billId).toString());
        if (create.bizCode() != 200) {
            return "FAIL:生成收款码失败：" + create.message();
        }
        String payNo = create.data().path("payNo").asText("");
        BigDecimal qrAmount = new BigDecimal(create.data().path("amount").asText("0"));
        if (payNo.isBlank() || qrAmount.signum() <= 0) {
            return "FAIL:收款码缺单号或金额（payNo=" + payNo + "，amount=" + qrAmount + "）";
        }
        // 同一账单再生成一次：允许复用或刷新，但不能把账单锁死
        CallResult again = http.post("/charge/qrPay/create", c.cashier.token(),
                http.mapper().createObjectNode().put("billId", billId).toString());
        if (again.bizCode() != 200) {
            return "FAIL:同一账单二次生成收款码被拒：" + again.message();
        }
        CallResult close = http.post("/charge/qrPay/close", c.cashier.token(),
                http.mapper().createObjectNode().put("payNo", payNo).toString());
        if (close.bizCode() != 200) {
            return "FAIL:关闭收款码失败：" + close.message();
        }
        CallResult result = http.post("/charge/qrPay/queryResult", c.cashier.token(),
                http.mapper().createObjectNode().put("payNo", payNo).toString());
        if (result.bizCode() != 200) {
            return "FAIL:查收款码状态失败：" + result.message();
        }
        int payStatus = result.data().path("payStatus").asInt(-1);
        if (payStatus != 2) {
            return "FAIL:关闭后状态不是已关闭（payStatus=" + payStatus + "）";
        }
        // 关掉收款码不等于账单作废，现金通道必须还能收
        if (!payBill(c, billId, amountOf(c, billId, "payableAmount"))) {
            return "FAIL:关闭收款码后账单收不了现金";
        }
        return null;
    }

    // ── 欠费 ───────────────────────────────────────────────

    private String arrearsBoard() {
        // 欠费看板是只读查询（策略 + 分页），用管理员身份看不违反「只读」定位。
        // charge:arrearsControl:list 目前只挂在 10012 上，医保结算员(10027)还没有这个码，换过去会 403。
        RoleSession auditor = pool.one("admin");
        if (auditor == null) {
            return "FAIL:缺能看欠费管控的账号（charge:arrearsControl:list 目前只在 10012）";
        }
        CallResult policy = http.get("/charge/inpatient/arrears/policy", auditor.token());
        if (policy.bizCode() != 200) {
            return "FAIL:读欠费策略失败：" + policy.message();
        }
        if (policy.data().has("stopEnabled") && policy.data().path("stopEnabled").isMissingNode()) {
            return "FAIL:欠费策略里没有停诊开关，前端无法渲染";
        }
        CallResult board = http.post("/charge/inpatient/arrears/board", auditor.token(),
                http.mapper().createObjectNode().put("keyword", "").put("pageNum", 1).put("pageSize", 10)
                        .toString());
        if (board.bizCode() != 200) {
            return "FAIL:欠费看板查询失败：" + board.message();
        }
        if (!board.data().has("records")) {
            return "FAIL:欠费看板没有 records，分页结构不对";
        }
        return null;
    }

    // ── 退费申请 ───────────────────────────────────────────

    private String refundApplyGate() {
        EdgeScenarios.Ctx c = edge.newVisit();
        if (c.error != null) {
            return c.error;
        }
        if (!edge.payRegist(c)) {
            return "FAIL:缴挂号费失败（" + c.error + "）";
        }
        long billId = c.billId;
        BigDecimal paid = amountOf(c, billId, "paidAmount");
        if (paid.signum() <= 0) {
            return "SKIP:挂号单零元，没有可退的钱";
        }
        ObjectNode apply = http.mapper().createObjectNode();
        apply.put("billId", billId);
        apply.put("refundType", 5);
        apply.put("refundReason", "边角用例：退费申请闸门");
        apply.put("refundAmount", paid);
        CallResult created = http.post("/charge/refund/applyRefund", c.cashier.token(), apply.toString());
        if (created.bizCode() != 200) {
            return "FAIL:发起退费申请失败：" + created.message();
        }
        long applyId = created.data().path("id").asLong();
        if (applyId <= 0) {
            return "FAIL:退费申请没返回单号";
        }
        ObjectNode exec = http.mapper().createObjectNode();
        exec.put("id", applyId);
        CallResult beforeAudit = http.post("/charge/refund/executeRefund", c.cashier.token(),
                exec.toString());
        if (beforeAudit.bizCode() == 200) {
            return "FAIL:未审批的退费申请直接执行成功了，审批形同虚设";
        }
        ObjectNode discard = http.mapper().createObjectNode();
        discard.put("id", applyId);
        discard.put("reason", "边角用例收尾");
        CallResult discarded = http.post("/charge/refund/discardApply", c.cashier.token(),
                discard.toString());
        if (discarded.bizCode() != 200) {
            return "FAIL:作废退费申请失败：" + discarded.message();
        }
        CallResult afterDiscard = http.post("/charge/refund/executeRefund", c.cashier.token(),
                exec.toString());
        if (afterDiscard.bizCode() == 200) {
            return "FAIL:已作废的退费申请还能执行";
        }
        return null;
    }

    // ── 脚手架 ─────────────────────────────────────────────

    private long unpaidBill(EdgeScenarios.Ctx c) {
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
        return billId;
    }

    /** 结诊会自动出账，这里只按账单类型捞那张已生成的单（出账有百毫秒空窗，重试几次）。 */
    private long billByType(EdgeScenarios.Ctx c, int billType) {
        for (int i = 0; i < 5; i++) {
            CallResult list = http.post("/charge/settlementBill/listPage", c.cashier.token(),
                    http.mapper().createObjectNode()
                            .put("encounterType", 1).put("encounterId", c.registId)
                            .put("pageNum", 1).put("pageSize", 10).toString());
            if (list.bizCode() == 200) {
                for (JsonNode n : list.data().path("records")) {
                    if (n.path("billType").asInt(0) == billType) {
                        return n.path("id").asLong();
                    }
                }
            }
            sleep(400);
        }
        return 0;
    }

    private long settleEncounter(EdgeScenarios.Ctx c) {
        ObjectNode st = http.mapper().createObjectNode();
        st.put("encounterType", 1);
        st.put("encounterId", c.registId);
        st.put("billType", 2);
        st.put("settlementMode", 1);
        CallResult settled = http.post("/charge/settlementBill/settle", c.cashier.token(), st.toString());
        if (settled.bizCode() != 200) {
            lastSettleErr = settled.message();
            return 0;
        }
        return settled.data().path("id").asLong();
    }

    private boolean payBill(EdgeScenarios.Ctx c, long billId, BigDecimal amount) {
        if (amount.signum() <= 0) {
            return true;
        }
        ObjectNode pay = http.mapper().createObjectNode();
        pay.put("billId", billId);
        pay.put("sourceType", 1);
        pay.put("requestId", UUID.randomUUID().toString());
        ObjectNode item = pay.putArray("items").addObject();
        item.put("payMethod", 1);
        item.put("amount", amount);
        return http.post("/charge/settlementBill/pay", c.cashier.token(), pay.toString()).bizCode() == 200;
    }

    private CallResult detail(EdgeScenarios.Ctx c, long billId) {
        return http.get("/charge/settlementBill/getDetailById?id=" + billId, c.cashier.token());
    }

    private BigDecimal amountOf(EdgeScenarios.Ctx c, long billId, String field) {
        CallResult d = detail(c, billId);
        return new BigDecimal(d.data().path(field).asText("0"));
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
            m.put("costMs", 0);
        }
        return m;
    }

    @FunctionalInterface
    private interface Probe {
        String run() throws Exception;
    }
}

