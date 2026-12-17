package com.cs.simlab.biz.journey;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.biz.persona.DeptProfile;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 财务结算域：住院预交金、费用记账与红冲、中途结算、出院结算（含欠费）、
 * 退费申请审批链、发票开具/作废/重开、财务日结（落库+审核+对账）。
 *
 * <p>门诊收费（挂号/诊间/退费/发票）在 {@link FinanceScenarios} 与 {@link MoneyEdgeScenarios} 里跑过，
 * 但住院这一段只有「出院前结清」一条顺风路径，中途结算、预交金抵扣、欠费出账、
 * 退费申请审批、日结落库都没进过包。这里补的就是「钱从账户进账单、再从账单退回账户」这一整段。
 *
 * <p>每条用例自带造数：开一位在院患者 → 记账 → 结算/收款 → 出院，失败路径断言「第二次必须被拦」。
 */
public final class SettlementScenarios {

    private static final int BED_FREE = 1;
    private static final int ADMIT_IN_HOSPITAL = 1;
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    /**
     * 护理文书的 measureTime 是 LocalDateTime，Jackson 只认 ISO 的「T」分隔，
     * 用上面的 TS（空格分隔）会被挡成 400 JSON parse error——三测一条都进不去。
     */
    private static final DateTimeFormatter ISO_TS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

    private final BizSimProperties props;
    private final JsonHttp http;
    private final RolePool pool;
    private final EdgeScenarios edge;
    /** 收费台扫码收款（HIS → chaipay → HIS）；住院中途结算收款优先走它，失败回退现金。 */
    private final ChaipayPayer qrPayer;

    /** 造数失败的具体原因，别让「找不到空床」盖住 403/接口改名的真实问题。 */
    private String lastReason = "";
    /** 供后续用例复用的单据：中途结算账单、出院结算账单与对应患者信息。 */
    private long lastPaidBillId;
    private long lastDischargeBillId;
    /** 住院中途结算账单：按行部分退只在这种单上做（出院结算单必须整单撤销重结） */
    private long lastMidBillId;
    /** 出院结算对应的住院号，撤销重结要按它再走一次结算 */
    private long lastDischargeAdmissionId;
    private long lastPatientId;
    private String lastPatientName = "";
    private String lastPatientNo = "";
    /** 本次跑批已经用过的患者：出院没办成时别让下一条用例再撞「已在院」。 */
    private final Set<Long> usedPatients = new HashSet<>();

    public SettlementScenarios(BizSimProperties props, JsonHttp http, RolePool pool, EdgeScenarios edge) {
        this.props = props;
        this.http = http;
        this.pool = pool;
        this.edge = edge;
        this.qrPayer = new ChaipayPayer(props, http, null);
    }

    public List<Map<String, Object>> runAll() {
        List<Map<String, Object>> out = new ArrayList<>();
        out.add(guard("住院预交金充退闭环", "充值 2000 → 余额 2000 → 退 500 → 余额 1500；余额/个账不能当预交金来源", this::prepayLoop));
        out.add(guard("费用记账幂等与红冲", "同源重复记账不重复入账；红冲后可再冲、超量必拒", this::feeBookAndReverse));
        out.add(guard("住院中途结算", "记账 3 行 → 中途结算 → 全额收款 → 账单结清", this::midStaySettle));
        out.add(guard("出院结算（余额抵扣+欠费出账）", "余额抵一部分、差额挂欠费；未付清仍可出院", this::dischargeSettle));
        out.add(guard("退费申请审批执行链", "未审批禁执行、审批通过可执行、执行后二次执行被拒", this::refundApplyChain));
        out.add(guard("出院结算撤销重结", "按行退被拒；整单撤销后原单作废；无待结算费用时重新结算被拒", this::dischargeReverse));
        out.add(guard("发票开具/作废/重开", "一账单一有效票；重复开票被拒；作废后可重开", this::invoiceLifecycle));
        out.add(guard("财务日结（落库+审核+对账）", "昨天的账可日结、重复日结被拒、审核后可查三级对账", this::daySettlement));
        return out;
    }

    /** DRG/DIP 单独一包：分组模拟与按病种付费结算、特例单议不在门诊收费包里混跑。 */
    public List<Map<String, Object>> runDrg() {
        List<Map<String, Object>> out = new ArrayList<>();
        out.add(guard("DRG 分组模拟（批量/单条）", "最近病案首页批量入组落库；单条重跑覆盖不新增", this::drgSimulate));
        out.add(guard("DRG/DIP 按病种付费结算", "出院结算账单测算落库；特例单议申请→提交→审核", this::medpaySettle));
        return out;
    }

    // ── 预交金 ─────────────────────────────────────────────

    private String prepayLoop() {
        Placement p = place();
        if (p == null) {
            return "SKIP:" + lastReason;
        }
        RoleSession cashier = pool.one("cashier");
        if (cashier == null) {
            return "FAIL:缺收费员账号";
        }
        try {
            String err = prepay(cashier, p.admissionId, 1, new BigDecimal("2000"), "仿真：入院预交金充值");
            if (err != null) {
                return "FAIL:" + err;
            }
            BigDecimal balance = balance(cashier, p.admissionId);
            if (balance.compareTo(new BigDecimal("2000")) != 0) {
                return "FAIL:充值 2000 后余额是 " + balance;
            }
            err = prepay(cashier, p.admissionId, 2, new BigDecimal("500"), "仿真：退部分预交金");
            if (err != null) {
                return "FAIL:退预交金失败：" + err;
            }
            balance = balance(cashier, p.admissionId);
            if (balance.compareTo(new BigDecimal("1500")) != 0) {
                return "FAIL:退 500 后余额是 " + balance + "，应为 1500";
            }
            // 院内余额/医保个账不能当预交金来源：日结会凭空多出一块现金
            ObjectNode bad = http.mapper().createObjectNode();
            bad.put("admissionId", p.admissionId);
            bad.put("prepayType", 1);
            bad.put("amount", new BigDecimal("100"));
            bad.put("payMethod", 5);
            bad.put("remark", "边角：余额当预交金来源");
            CallResult badR = http.post("/charge/inpatient/account/prepay/save", cashier.token(), bad.toString());
            if (badR.bizCode() == 200) {
                return "FAIL:用院内余额充预交金被接受（现金抽屉会凭空多 100）";
            }
            return null;
        } finally {
            settleAndDischarge(p, 1);
        }
    }

    // ── 记账 ───────────────────────────────────────────────

    private String feeBookAndReverse() {
        Placement p = place();
        if (p == null) {
            return "SKIP:" + lastReason;
        }
        RoleSession cashier = pool.one("cashier");
        if (cashier == null) {
            return "FAIL:缺收费员账号";
        }
        try {
            long sourceId = p.admissionId * 10 + 1;
            CallResult first = book(cashier, p, 7, "床位费", new BigDecimal("100"), new BigDecimal("1"), sourceId);
            if (first.bizCode() != 200) {
                return "FAIL:首次记账失败：" + first.message();
            }
            long feeId = first.data().path("id").asLong();
            if (feeId <= 0) {
                return "FAIL:记账返回没有流水ID";
            }
            // 同一来源单据同一项目重复记账：执行重试不能记两次钱
            CallResult again = book(cashier, p, 7, "床位费", new BigDecimal("100"), new BigDecimal("1"), sourceId);
            if (again.bizCode() == 200 && again.data().path("id").asLong() != feeId) {
                return "FAIL:同源同项目重复记账又落了一行（" + again.data().path("id").asLong() + "）";
            }
            ObjectNode rev = http.mapper().createObjectNode();
            rev.put("feeId", feeId);
            rev.put("reason", "仿真：记账行红冲");
            CallResult reversed = http.post("/charge/feeRecord/reverse", cashier.token(), rev.toString());
            if (reversed.bizCode() != 200) {
                return "FAIL:记账行红冲失败：" + reversed.message();
            }
            CallResult twice = http.post("/charge/feeRecord/reverse", cashier.token(), rev.toString());
            if (twice.bizCode() == 200) {
                return "FAIL:已红冲的记账行还能再红冲一次（账会被冲成负数）";
            }
            return null;
        } finally {
            settleAndDischarge(p, 1);
        }
    }

    // ── 中途结算 ───────────────────────────────────────────

    private String midStaySettle() {
        Placement p = place();
        if (p == null) {
            return "SKIP:" + lastReason;
        }
        RoleSession cashier = pool.one("cashier");
        if (cashier == null) {
            return "FAIL:缺收费员账号";
        }
        try {
            long s1 = p.admissionId * 10 + 2;
            long s2 = p.admissionId * 10 + 3;
            long s3 = p.admissionId * 10 + 4;
            String err = bookOrErr(cashier, p, 7, "床位费", new BigDecimal("100"), new BigDecimal("2"), s1);
            if (err != null) {
                return "FAIL:" + err;
            }
            err = bookOrErr(cashier, p, 7, "护理费", new BigDecimal("50"), new BigDecimal("2"), s2);
            if (err != null) {
                return "FAIL:" + err;
            }
            err = bookOrErr(cashier, p, 5, "检查费", new BigDecimal("300"), new BigDecimal("1"), s3);
            if (err != null) {
                return "FAIL:" + err;
            }
            ObjectNode settle = http.mapper().createObjectNode();
            settle.put("encounterType", 2);
            settle.put("encounterId", p.admissionId);
            settle.put("billType", 3);
            settle.put("settlementMode", 1);
            settle.put("remark", "仿真：住院中途结算");
            CallResult bill = http.post("/charge/settlementBill/settle", cashier.token(), settle.toString());
            if (bill.bizCode() != 200) {
                return "FAIL:中途结算失败：" + bill.message();
            }
            long billId = bill.data().path("id").asLong();
            BigDecimal payable = new BigDecimal(bill.data().path("payableAmount").asText("0"));
            if (payable.compareTo(new BigDecimal("600")) != 0) {
                return "FAIL:中途结算应缴 " + payable + "，记账合计应为 600";
            }
            boolean paidOk = false;
            if (qrPayer.enabled()) {
                ChaipayPayer.Outcome qr = qrPayer.payBill(cashier, billId);
                if (qr.booked()) {
                    paidOk = true;
                } else if (qr.status() == ChaipayPayer.Status.PAID_UNBOOKED) {
                    return "FAIL:中途结算扫码已实收但 HIS 未落账：" + qr.reason();
                }
            }
            if (!paidOk) {
                CallResult paid = pay(cashier, billId, payable);
                if (paid.bizCode() != 200) {
                    return "FAIL:中途结算收款失败：" + paid.message();
                }
            }
            int status = billStatus(cashier, billId);
            if (status != 3) {
                return "FAIL:收完款账单状态不是已结清（billStatus=" + status + "）";
            }
            lastPaidBillId = billId;
            lastMidBillId = billId;
            // 同一段费用再结一次：没有待结算行，必须拒
            CallResult again = http.post("/charge/settlementBill/settle", cashier.token(), settle.toString());
            if (again.bizCode() == 200) {
                return "FAIL:已结清的费用又出了一张中途结算账单";
            }
            return null;
        } finally {
            settleAndDischarge(p, 1);
        }
    }

    // ── 出院结算 ───────────────────────────────────────────

    private String dischargeSettle() {
        Placement p = place();
        if (p == null) {
            return "SKIP:" + lastReason;
        }
        RoleSession cashier = pool.one("cashier");
        if (cashier == null) {
            return "FAIL:缺收费员账号";
        }
        try {
            String err = prepay(cashier, p.admissionId, 1, new BigDecimal("1000"), "仿真：出院结算前预交");
            if (err != null) {
                return "FAIL:" + err;
            }
            long s1 = p.admissionId * 10 + 5;
            err = bookOrErr(cashier, p, 7, "床位费", new BigDecimal("150"), new BigDecimal("5"), s1);
            if (err != null) {
                return "FAIL:" + err;
            }
            err = bookOrErr(cashier, p, 5, "检查费", new BigDecimal("750"), new BigDecimal("1"), p.admissionId * 10 + 6);
            if (err != null) {
                return "FAIL:" + err;
            }
            ObjectNode settle = http.mapper().createObjectNode();
            settle.put("admissionId", p.admissionId);
            settle.put("settleMode", 1);
            settle.put("remark", "仿真：出院结算（余额抵扣）");
            CallResult r = http.post("/charge/inpatient/account/settlement/settle", cashier.token(), settle.toString());
            if (r.bizCode() != 200) {
                return "FAIL:出院结算失败：" + r.message();
            }
            long billId = r.data().path("id").asLong();
            BigDecimal payable = new BigDecimal(r.data().path("payableAmount").asText("0"));
            BigDecimal used = new BigDecimal(r.data().path("balanceUsed").asText("0"));
            BigDecimal arrears = new BigDecimal(r.data().path("arrearsAmount").asText("0"));
            if (payable.compareTo(new BigDecimal("1500")) != 0) {
                return "FAIL:出院结算应缴 " + payable + "，记账合计应为 1500";
            }
            if (used.compareTo(new BigDecimal("1000")) != 0) {
                return "FAIL:预交金抵扣 " + used + "，应抵 1000";
            }
            if (arrears.compareTo(new BigDecimal("500")) != 0) {
                return "FAIL:欠费 " + arrears + "，应为 500";
            }
            lastDischargeBillId = billId;
            lastDischargeAdmissionId = p.admissionId;
            lastPatientId = p.patientId;
            lastPatientName = p.patientName;
            lastPatientNo = p.patientNo;
            String disErr = discharge(p);
            if (disErr != null) {
                return "FAIL:" + disErr;
            }
            return null;
        } catch (Exception e) {
            return "FAIL:异常 " + e.getMessage();
        }
    }

    // ── 退费申请 ───────────────────────────────────────────

    private String refundApplyChain() {
        if (lastMidBillId <= 0 || lastPatientId <= 0) {
            return "SKIP:中途结算账单没造出来，退费申请无单可退";
        }
        RoleSession cashier = pool.one("cashier");
        if (cashier == null) {
            return "FAIL:缺收费员账号";
        }
        BigDecimal paid = paidAmount(cashier, lastMidBillId);
        if (paid.signum() <= 0) {
            return "SKIP:中途结算账单实收为 0，退不出钱";
        }
        // 退费按账单行整条退，不能退 1000 这种行内金额
        Line line = refundableLine(cashier, lastMidBillId, paid);
        if (line == null) {
            return "SKIP:账单里没有可整条退的明细行";
        }
        BigDecimal refundAmount = line.amount;
        ObjectNode apply = http.mapper().createObjectNode();
        apply.put("billId", lastMidBillId);
        apply.put("patientId", lastPatientId);
        apply.put("patientNo", lastPatientNo);
        apply.put("patientName", lastPatientName);
        apply.put("refundType", 5);
        apply.put("refundReason", "仿真：住院中途结算后退费申请");
        apply.put("refundAmount", refundAmount);
        CallResult applied = http.post("/charge/refund/applyRefund", cashier.token(), apply.toString());
        if (applied.bizCode() != 200) {
            return "FAIL:退费申请提交失败：" + applied.message();
        }
        long applyId = applied.data().path("id").asLong();
        if (applyId <= 0) {
            return "FAIL:退费申请没有返回申请ID";
        }
        ObjectNode exec = http.mapper().createObjectNode();
        exec.put("id", applyId);
        exec.put("refundBy", "仿真");
        CallResult beforeAudit = http.post("/charge/refund/executeRefund", cashier.token(), exec.toString());
        if (beforeAudit.bizCode() == 200) {
            return "FAIL:未审批的退费申请被执行了";
        }
        ObjectNode audit = http.mapper().createObjectNode();
        audit.put("id", applyId);
        audit.put("approved", true);
        audit.put("remark", "仿真：审批通过");
        CallResult audited = http.post("/charge/refund/auditApply", cashier.token(), audit.toString());
        if (audited.bizCode() != 200) {
            return "FAIL:退费申请审批失败：" + audited.message();
        }
        CallResult executed = http.post("/charge/refund/executeRefund", cashier.token(), exec.toString());
        if (executed.bizCode() != 200) {
            return "FAIL:审批通过后执行退费失败：" + executed.message();
        }
        CallResult twice = http.post("/charge/refund/executeRefund", cashier.token(), exec.toString());
        if (twice.bizCode() == 200) {
            return "FAIL:同一退费申请被执行两次";
        }
        return null;
    }

    // ── 出院结算撤销重结 ────────────────────────────────────

    private String dischargeReverse() {
        long billId = lastDischargeBillId;
        if (billId <= 0) {
            return "SKIP:出院结算账单没造出来，无从撤销";
        }
        RoleSession cashier = pool.one("cashier");
        if (cashier == null) {
            return "FAIL:缺收费员账号";
        }
        BigDecimal paid = paidAmount(cashier, billId);
        // ① 出院结算单只能整单撤销，按行退必须在账单层就被拦住
        Line line = refundableLine(cashier, billId, paid);
        if (line != null) {
            ObjectNode part = http.mapper().createObjectNode();
            part.put("billId", billId);
            part.put("reason", "仿真：试图按行部分退出院结算单");
            part.put("sourceType", 5);
            ArrayNode one = part.putArray("feeIds");
            one.add(line.feeId);
            CallResult r = http.post("/charge/settlementBill/refund", cashier.token(), part.toString());
            if (r.bizCode() == 200) {
                return "FAIL:出院结算单被按行部分退费了（应整单撤销重结）";
            }
            if (!r.message().contains("整单")) {
                return "FAIL:按行退被拦住但提示不对：" + r.message();
            }
        }
        // ② 整单退 = 撤销结算：钱退完、费用冲完、原账单置作废
        List<Long> feeIds = allFeeIds(cashier, billId);
        if (feeIds.isEmpty()) {
            return "SKIP:出院结算账单没有明细行";
        }
        ObjectNode whole = http.mapper().createObjectNode();
        whole.put("billId", billId);
        whole.put("reason", "仿真：整单撤销出院结算");
        whole.put("sourceType", 5);
        ArrayNode all = whole.putArray("feeIds");
        feeIds.forEach(all::add);
        CallResult w = http.post("/charge/settlementBill/refund", cashier.token(), whole.toString());
        if (w.bizCode() != 200) {
            return "FAIL:整单撤销失败：" + w.message();
        }
        int st = billStatus(cashier, billId);
        if (st != 4) {
            return "FAIL:整单撤销后原结算单状态 " + st + "，应为 4-已作废";
        }
        // ③ 撤销后若没调整计费，重新结算应被拒（不能凭空再结算一次）
        if (lastDischargeAdmissionId > 0) {
            ObjectNode resettle = http.mapper().createObjectNode();
            resettle.put("admissionId", lastDischargeAdmissionId);
            resettle.put("settlementMode", 1);
            resettle.put("remark", "仿真：撤销后未调整计费就重结");
            CallResult again = http.post("/charge/inpatient/account/settlement/settle", cashier.token(), resettle.toString());
            if (again.bizCode() == 200) {
                return "FAIL:撤销结算后没有待结算费用，却重新结算成功";
            }
        }
        return null;
    }

    private List<Long> allFeeIds(RoleSession who, long billId) {
        List<Long> ids = new ArrayList<>();
        CallResult d = http.get("/charge/settlementBill/getDetailById?id=" + billId, who.token());
        if (d.bizCode() != 200) {
            return ids;
        }
        for (JsonNode it : d.data().path("items")) {
            long feeId = it.path("feeRecordId").asLong();
            if (feeId > 0) {
                ids.add(feeId);
            }
        }
        return ids;
    }

    // ── 发票 ───────────────────────────────────────────────

    private String invoiceLifecycle() {
        long billId = lastPaidBillId;
        RoleSession cashier = pool.one("cashier");
        if (cashier == null) {
            return "FAIL:缺收费员账号";
        }
        if (billId <= 0) {
            // 没有可复用账单时，从最近已结清的住院账单里挑一张
            billId = recentPaidInpatientBill(cashier);
        }
        if (billId <= 0) {
            return "SKIP:找不到已结清账单，开不了票";
        }
        ObjectNode issue = http.mapper().createObjectNode();
        issue.put("billId", billId);
        issue.put("invoiceType", 2);
        issue.put("remark", "仿真：电子发票");
        CallResult first = http.post("/charge/invoice/issue", cashier.token(), issue.toString());
        if (first.bizCode() != 200) {
            // 收款时可能已自动开票，这里按「已有一张有效票」继续验作废重开
            long exist = findInvoice(cashier, billId, 1);
            if (exist <= 0) {
                return "FAIL:开票失败：" + first.message();
            }
            return voidAndReissue(cashier, billId, exist);
        }
        long invoiceId = first.data().path("id").asLong();
        CallResult dup = http.post("/charge/invoice/issue", cashier.token(), issue.toString());
        if (dup.bizCode() == 200) {
            return "FAIL:同一账单开了第二张有效发票";
        }
        return voidAndReissue(cashier, billId, invoiceId);
    }

    private String voidAndReissue(RoleSession cashier, long billId, long invoiceId) {
        ObjectNode print = http.mapper().createObjectNode();
        CallResult printed = http.post("/charge/invoice/printInvoice?id=" + invoiceId, cashier.token(), print.toString());
        if (printed.bizCode() != 200) {
            return "FAIL:发票打印失败：" + printed.message();
        }
        ObjectNode v = http.mapper().createObjectNode();
        v.put("id", invoiceId);
        v.put("reason", "仿真：发票作废重开");
        CallResult voided = http.post("/charge/invoice/voidInvoice", cashier.token(), v.toString());
        if (voided.bizCode() != 200) {
            return "FAIL:发票作废失败：" + voided.message();
        }
        ObjectNode issue = http.mapper().createObjectNode();
        issue.put("billId", billId);
        issue.put("invoiceType", 2);
        issue.put("remark", "仿真：作废后重开");
        CallResult re = http.post("/charge/invoice/issue", cashier.token(), issue.toString());
        if (re.bizCode() != 200) {
            return "FAIL:作废后重开失败：" + re.message();
        }
        return null;
    }

    // ── 财务日结 ───────────────────────────────────────────

    private Line refundableLine(RoleSession cashier, long billId, BigDecimal paid) {
        CallResult d = http.get("/charge/settlementBill/getDetailById?id=" + billId, cashier.token());
        if (d.bizCode() != 200) {
            return null;
        }
        for (JsonNode it : d.data().path("items")) {
            BigDecimal amt = new BigDecimal(it.path("amount").asText("0"));
            long feeId = it.path("feeRecordId").asLong();
            if (amt.signum() > 0 && amt.compareTo(paid) <= 0) {
                return new Line(feeId, amt);
            }
        }
        return null;
    }

    /** 账单里的一条明细行：红冲要按记账行退，光有金额不行。 */
    private static final class Line {
        final long feeId;
        final BigDecimal amount;

        Line(long feeId, BigDecimal amount) {
            this.feeId = feeId;
            this.amount = amount;
        }
    }

    private String daySettlement() {
        RoleSession who = pool.one("cashier");
        if (who == null) {
            return "FAIL:缺收费员账号（日结是收费窗口的活，管理员不代做）";
        }
        String lastErr = "近三个账期都已日结，没有新账可结";
        // 账期可能已经被前次跑批结过：往前找第一个还没归档的自然日
        for (int back = 1; back <= 3; back++) {
            String date = LocalDate.now().minusDays(back).toString();
            ObjectNode run = http.mapper().createObjectNode();
            run.put("settleDate", date);
            run.put("remark", "仿真：日结");
            CallResult strict = http.post("/settlement/runDaySettlement", who.token(), run.toString());
            CallResult ok = strict;
            if (strict.bizCode() != 200) {
                String msg = strict.bizCode() + " " + strict.message();
                if (msg.contains("已审核") || msg.contains("不可重算")) {
                    if (reconcileOk(who, date)) {
                        return null;
                    }
                    lastErr = msg;
                    continue;
                }
                if (!msg.contains("未平") && !msg.contains("差异") && !msg.contains("交班")) {
                    return "FAIL:执行日结失败：" + msg;
                }
                // 人工放行差异：真实系统也是显式勾选 + 写理由才出单
                ObjectNode forced = http.mapper().createObjectNode();
                forced.put("settleDate", date);
                forced.put("allowDiff", true);
                forced.put("remark", "仿真：门诊收款未交班属跨日归集，人工放行差异");
                ok = http.post("/settlement/runDaySettlement", who.token(), forced.toString());
                if (ok.bizCode() != 200) {
                    lastErr = "放行差异后仍出不了日结单：" + ok.message();
                    continue;
                }
            }
            long id = ok.data().path("id").asLong();
            if (id <= 0) {
                return "FAIL:日结没有返回日结单ID";
            }
            ObjectNode audit = http.mapper().createObjectNode();
            audit.put("id", id);
            audit.put("auditRemark", "仿真：财务复核通过");
            CallResult audited = http.post("/settlement/dayAudit", who.token(), audit.toString());
            if (audited.bizCode() != 200) {
                return "FAIL:日结审核失败：" + audited.message();
            }
            // 已审核归档的日期再日结一次：必须拒（不能重算已归档的账）
            CallResult again = http.post("/settlement/runDaySettlement", who.token(), run.toString());
            if (again.bizCode() == 200) {
                return "FAIL:已审核的日结日又被重算一次";
            }
            if (!reconcileOk(who, date)) {
                return "FAIL:三级对账查询失败";
            }
            return null;
        }
        return "FAIL:执行日结失败：" + lastErr;
    }

    private boolean reconcileOk(RoleSession who, String date) {
        CallResult rec = http.get("/settlement/reconcile?date=" + date, who.token());
        return rec.bizCode() == 200;
    }

    // ── DRG ───────────────────────────────────────────────

    private String drgSimulate() {
        // 入组是医保经办岗的活：437 号变更把 9072（report:drg:sim）收到医保结算员(10027)，
        // 系统管理员只留查看页签——拿 admin 跑模拟会直接 403。
        RoleSession settler = pool.one("insurance");
        if (settler == null) {
            return "FAIL:缺医保结算员账号（入组模拟要 report:drg:sim，管理员只有查看权）";
        }
        // HIS 的批量入组不传 ids 时按 s.id DESC 取 50 条；种子首页的 id 是 897…（8.9e18），
        // 比新造首页的雪花 id（2.1e18）大，新首页永远挤不进这 50 条 —— 看板上 DRG 结果
        // 一直停在老数据，就是这么来的。所以这里显式把「还没入组」的首页 id 带上。
        List<Long> ids = ungroupedSummaryIds(settler);
        ObjectNode batch = http.mapper().createObjectNode();
        batch.put("version", "3.0");
        if (!ids.isEmpty()) {
            var arr = batch.putArray("summaryIds");
            for (Long id : ids) {
                arr.add(id);
            }
        }
        CallResult r = http.post("/report/drg/simulateBatch", settler.token(), batch.toString());
        if (r.bizCode() != 200) {
            return "FAIL:DRG 批量模拟失败：" + r.message();
        }
        if (!ids.isEmpty()) {
            CallResult proof = http.post("/report/drg/result/listPage", settler.token(), pageQuery(200).toString());
            boolean covered = false;
            for (var n : proof.data().path("records")) {
                if (ids.contains(n.path("summaryId").asLong())) {
                    covered = true;
                    break;
                }
            }
            if (!covered) {
                return "FAIL:显式送进去的 " + ids.size() + " 份首页一份都没落结果";
            }
        }
        CallResult list = http.post("/report/drg/result/listPage", settler.token(), pageQuery(20).toString());
        if (list.bizCode() != 200 || list.data().path("records").isEmpty()) {
            return "FAIL:模拟结果没有落库（" + list.message() + "）";
        }
        int before = list.data().path("records").size();
        // 同一版重跑：upsert 覆盖，不新增结果行
        CallResult repeat = http.post("/report/drg/simulateBatch", settler.token(), batch.toString());
        if (repeat.bizCode() != 200) {
            return "FAIL:重跑 DRG 批量模拟失败：" + repeat.message();
        }
        CallResult after = http.post("/report/drg/result/listPage", settler.token(), pageQuery(20).toString());
        if (after.data().path("total").asLong() > list.data().path("total").asLong()) {
            return "FAIL:重跑新增了结果行（" + before + " → " + after.data().path("records").size() + "）";
        }
        return null;
    }

    /** 结果分页入参（pageNum/pageSize 两个字段，DIP 那边同名）。 */
    private ObjectNode pageQuery(int size) {
        ObjectNode page = http.mapper().createObjectNode();
        page.put("pageNum", 1);
        page.put("pageSize", size);
        return page;
    }

    /**
     * 还没入过组的病案首页 id：列表接口按 id 倒序返回，只取前 200 条，
     * 只挑 simDrgCode 为空的行，最多 60 条，避免一次把上百份首页塞进同步事务。
     */
    private List<Long> ungroupedSummaryIds(RoleSession settler) {
        List<Long> ids = new ArrayList<>();
        CallResult sl = http.get("/report/drg/summary/list?limit=200&version=3.0", settler.token());
        if (sl.bizCode() != 200) {
            return ids;
        }
        for (var n : sl.data().path("rows")) {
            if (!n.path("simDrgCode").isMissingNode() && !n.path("simDrgCode").isNull()) {
                continue;
            }
            long id = n.path("summaryId").asLong();
            if (id > 0) {
                ids.add(id);
            }
            if (ids.size() >= 60) {
                break;
            }
        }
        return ids;
    }

    private String medpaySettle() {
        // 医保结算/特例单议归医保结算员(10027)：管理员在医保付费页只剩查看权（437 号变更）
        RoleSession settler = pool.one("insurance");
        if (settler == null) {
            return "FAIL:缺医保结算员账号（医保结算要 medpay:settle:list，管理员只有查看权）";
        }
        long billId = lastDischargeBillId;
        if (billId <= 0) {
            // 账单列表挂的是收费窗口权限，医保结算员查不到（403 被当成「没有账单」）；
            // 查单用收费员，结算本身仍用医保结算员
            RoleSession reader = pool.one("cashier");
            billId = recentDischargeBill(reader != null ? reader : settler);
        }
        if (billId <= 0) {
            return "SKIP:没有出院结算账单，按病种付费无单可算";
        }
        CallResult r = http.post("/report/medpay/settle?billId=" + billId, settler.token(), "");
        if (r.bizCode() != 200) {
            return "FAIL:按病种付费结算失败：" + r.message();
        }
        long settleId = r.data().path("id").asLong();
        if (settleId <= 0) {
            return "FAIL:结算结果没有返回ID";
        }
        ObjectNode page = http.mapper().createObjectNode();
        page.put("pageNum", 1);
        page.put("pageSize", 10);
        CallResult list = http.post("/report/medpay/result/listPage", settler.token(), page.toString());
        if (list.bizCode() != 200 || list.data().path("records").isEmpty()) {
            return "FAIL:按病种付费结算结果没有落库";
        }
        ObjectNode appeal = http.mapper().createObjectNode();
        appeal.put("settleId", settleId);
        appeal.put("reasonType", 1);
        appeal.put("reasonDesc", "仿真：DRG 结算差异申诉");
        CallResult created = http.post("/report/medpay/appeal/create", settler.token(), appeal.toString());
        if (created.bizCode() != 200) {
            return "FAIL:特例单议创建失败：" + created.message();
        }
        long appealId = created.data().path("id").asLong();
        if (appealId <= 0) {
            return "FAIL:特例单议没有返回申请ID";
        }
        CallResult submitted = http.post("/report/medpay/appeal/submit?id=" + appealId, settler.token(), "");
        if (submitted.bizCode() != 200) {
            return "FAIL:特例单议提交失败：" + submitted.message();
        }
        ObjectNode review = http.mapper().createObjectNode();
        review.put("id", appealId);
        review.put("approved", true);
        review.put("reviewRemark", "仿真：医保办审核通过");
        CallResult reviewed = http.post("/report/medpay/appeal/review", settler.token(), review.toString());
        if (reviewed.bizCode() != 200) {
            return "FAIL:特例单议审核失败：" + reviewed.message();
        }
        CallResult withdraw = http.post("/report/medpay/appeal/withdraw?id=" + appealId, settler.token(), "");
        if (withdraw.bizCode() == 200) {
            return "FAIL:已审核的特例单议还能撤回";
        }
        return null;
    }

    // ── 造数与工具 ─────────────────────────────────────────

    private Placement place() {
        RoleSession doctor = doc();
        if (doctor == null) {
            lastReason = "缺住院医生岗位账号（respdoc/doctor）";
            return null;
        }
        // 查病区/床位、翻患者档案都是只读，管理员身份可以看；但入院登记是业务写操作，
        // ipd:inpatient:edit 只授给护士/护士长，必须落到该病区的本科室护理岗上。
        RoleSession reader = pool.one("admin");
        String readToken = reader != null ? reader.token() : doctor.token();
        CallResult wards = http.get("/patient/inpatient/ward/list", readToken);
        if (wards.bizCode() != 200) {
            lastReason = "病区列表取不到（" + wards.bizCode() + " " + wards.message() + "）";
            return null;
        }
        JsonNode ward = null;
        JsonNode anyWard = null;
        for (JsonNode w : wards.data()) {
            if (w.path("freeBeds").asInt(0) <= 0) {
                continue;
            }
            if (anyWard == null) {
                anyWard = w;
            }
            // 出院评估要按病种查标准：目前 HIS 只配了 I50/J18/S72 三套，
            // 收治方向优先落在有心衰/肺炎/股骨颈骨折标准的病区，评估单才签得下来
            String dn = w.path("deptName").asText("");
            if (dn.contains("心血管内科") || dn.contains("呼吸内科") || dn.contains("骨科")) {
                ward = w;
                break;
            }
        }
        if (ward == null) {
            ward = anyWard;
        }
        if (ward == null) {
            lastReason = "没有空床的病区";
            return null;
        }
        long wardId = ward.path("wardId").asLong();
        long wardDeptId = ward.path("deptId").asLong();
        RoleSession wardNurse = pool.wardNurseFor(wardDeptId);
        if (wardNurse == null) {
            lastReason = "病区 " + wardId + " 所属科室（" + wardDeptId
                    + "）缺护士/护士长岗位：入院登记要 ipd:inpatient:edit，不拿管理员代做";
            return null;
        }
        String actorToken = wardNurse.token();
        CallResult beds = http.get("/patient/inpatient/bed/list?wardId=" + wardId + "&bedStatus=" + BED_FREE,
                actorToken);
        JsonNode bed = null;
        if (beds.bizCode() == 200) {
            for (JsonNode b : beds.data()) {
                if (b.path("bedStatus").asInt(0) == BED_FREE) {
                    bed = b;
                    break;
                }
            }
        }
        if (bed == null) {
            lastReason = "病区 " + wardId + " 没有空闲床位";
            return null;
        }
        Set<Long> inHospital = inHospitalPatients(reader != null ? reader : doctor);
        List<Object[]> candidates = new ArrayList<>();
        outer:
        for (String role : new String[]{"cashier", "doctor"}) {
            RoleSession rs = "doctor".equals(role) ? doctor : pool.one(role);
            if (rs == null) {
                continue;
            }
            ObjectNode q = http.mapper().createObjectNode();
            q.put("pageNum", 1);
            q.put("pageSize", 40);
            CallResult r = http.post("/patient/listPage", rs.token(), q.toString());
            if (r.bizCode() != 200) {
                continue;
            }
            for (JsonNode n : r.data().path("records")) {
                long id = n.path("id").asLong();
                // 收治口径要跟病区科室对得上：心内/骨科不能收儿童，产科/妇科不能收男性。
                // 患者是从档案页捞的，年龄性别就写在记录里，顺手卡掉，别等入院后再露馅
                int age = n.path("age").asInt(-1);
                int gender = n.path("gender").asInt(0);
                if (age >= 0 && !DeptProfile.admits(ward.path("deptName").asText(""), age, gender)) {
                    continue;
                }
                if (id > 0 && !inHospital.contains(id) && !usedPatients.contains(id)) {
                    candidates.add(new Object[]{id, n.path("patientName").asText(""), n.path("patientNo").asText("")});
                    if (candidates.size() >= 8) {
                        break outer;
                    }
                }
            }
        }
        // 先走一次真实挂号拿一个新人：档案页按科室收口、首屏经常全是已在院的老人，
        // 靠翻页凑候选会一直撞「已有在院记录」
        try {
            EdgeScenarios.Ctx visit = edge.newVisit();
            if (visit != null && visit.error == null && visit.patientId > 0
                    && DeptProfile.admits(ward.path("deptName").asText(""), visit.age, visit.persona.gender())) {
                candidates.add(0, new Object[]{visit.patientId, visit.persona.name(), visit.patientNo});
            }
        } catch (Exception ignore) {
            // 挂号造人失败就退回档案页候选
        }
        if (candidates.isEmpty()) {
            lastReason = "患者列表里没有可入院患者";
            return null;
        }
        long deptId = ward.path("deptId").asLong();
        long bedId = bed.path("bedId").asLong();
        // 入院时间往前放 3 天：出院标准里「生命体征稳定 2 天」「复查化验」是按真实住院日判的，
        // 刚收进来两分钟的患者，评估单必然缺数据
        LocalDateTime admitAt = LocalDateTime.now().minusDays(3).withMinute(20).withSecond(0).withNano(0);
        // 主要诊断跟收治科室走，不能所有病区都造肺炎；挑有出院标准的病种
        WardDiagnosis.Case diag = dischargeableDiagnosis(ward.path("deptName").asText(""),
                ward.path("wardName").asText(""));
        String fail = "";
        // 在院名单偶尔取不到（列表字段口径不一致），那就靠 HIS 的二次校验兜底：撞上了换下一位
        for (Object[] c : candidates) {
            long patientId = (Long) c[0];
            ObjectNode body = http.mapper().createObjectNode();
            body.put("patientId", patientId);
            body.put("wardId", wardId);
            body.put("bedId", bedId);
            body.put("deptId", deptId);
            body.put("admitDoctorId", doctor.employeeId());
            body.put("admitTime", admitAt.format(TS));
            body.put("admitWay", 1);
            body.put("admitDiagnosisName", diag.name());
            body.put("admitDiagnosisCode", diag.icd());
            body.put("diagnosis", diag.name());
            CallResult admitted = http.post("/patient/inpatient/admit", actorToken, body.toString());
            if (admitted.bizCode() != 200 && admitted.message() != null && admitted.message().contains("床位")) {
                // 床位是抢手资源：巡检/别的剧本可能刚占了刚查到的那张，换一张再试
                JsonNode retry = firstFreeBed(actorToken, wardId);
                if (retry != null) {
                    bedId = retry.path("bedId").asLong();
                    body.put("bedId", bedId);
                    admitted = http.post("/patient/inpatient/admit", actorToken, body.toString());
                }
            }
            if (admitted.bizCode() != 200) {
                usedPatients.add(patientId);
                fail = admitted.bizCode() + " " + admitted.message();
                continue;
            }
            Placement p = new Placement();
            p.patientId = patientId;
            p.patientName = String.valueOf(c[1]);
            p.patientNo = String.valueOf(c[2]);
            p.admissionId = parseLong(admitted.data().asText("0"));
            p.wardId = wardId;
            p.bedId = bedId;
            p.admitTime = admitAt;
            p.deptId = deptId;
            p.diagnosisName = diag.name();
            p.doctorId = doctor.employeeId();
            p.doctorToken = doctor.token();
            p.doctor = doctor;
            usedPatients.add(patientId);
            if (p.admissionId <= 0) {
                lastReason = "入院接口没有返回入院ID";
                return null;
            }
            return p;
        }
        lastReason = "入院办理失败 " + fail;
        return null;
    }

    /**
     * 出院评估要按病种查标准（biz_discharge_criteria 目前只配了 I50 / J18 / S72 三套），
     * 结算剧本挑得到标准的那三种诊断；其余科室仍按 WardDiagnosis 取，评估走不通就如实报缺口。
     */
    private static WardDiagnosis.Case dischargeableDiagnosis(String deptName, String wardName) {
        String key = deptName == null ? "" : deptName;
        if (key.contains("心血管内科")) {
            return WardDiagnosis.of("慢性心力衰竭急性加重", "I50.900");
        }
        if (key.contains("呼吸内科")) {
            return WardDiagnosis.of("社区获得性肺炎", "J18.900");
        }
        if (key.contains("骨科")) {
            return WardDiagnosis.of("股骨颈骨折", "S72.001");
        }
        return WardDiagnosis.pick(deptName, wardName);
    }

    /** 病区里第一张空闲床位；入院撞床位时换一张再试，取不到返回 null。 */
    private JsonNode firstFreeBed(String token, long wardId) {
        CallResult r = http.get("/patient/inpatient/bed/list?wardId=" + wardId + "&bedStatus=" + BED_FREE, token);
        if (r.bizCode() != 200) {
            return null;
        }
        for (JsonNode b : r.data()) {
            if (b.path("bedStatus").asInt(0) == BED_FREE) {
                return b;
            }
        }
        return null;
    }

    private Set<Long> inHospitalPatients(RoleSession doctor) {
        Set<Long> ids = new HashSet<>();
        ObjectNode q = http.mapper().createObjectNode();
        q.put("pageNum", 1);
        q.put("pageSize", 200);
        CallResult r = http.post("/patient/inpatient/listPage", doctor.token(), q.toString());
        if (r.bizCode() != 200) {
            return ids;
        }
        for (JsonNode n : r.data().path("records")) {
            if (n.path("admitStatus").asInt(ADMIT_IN_HOSPITAL) == ADMIT_IN_HOSPITAL) {
                long id = n.path("patientId").asLong();
                if (id > 0) {
                    ids.add(id);
                }
            }
        }
        return ids;
    }

    private CallResult book(RoleSession cashier, Placement p, int itemType, String itemName,
                            BigDecimal price, BigDecimal quantity, long sourceId) {
        ObjectNode b = http.mapper().createObjectNode();
        b.put("patientId", p.patientId);
        b.put("patientNo", p.patientNo);
        b.put("patientName", p.patientName);
        b.put("encounterType", 2);
        b.put("encounterId", p.admissionId);
        b.put("deptId", p.deptId);
        b.put("doctorId", p.doctorId);
        b.put("itemType", itemType);
        b.put("itemCode", "SIM-" + itemType + "-" + sourceId);
        b.put("itemName", itemName);
        b.put("unit", "次");
        b.put("price", price);
        b.put("quantity", quantity);
        b.put("sourceType", 8);
        b.put("sourceId", sourceId);
        b.put("sourceNo", "SIMFY" + sourceId);
        b.put("catalogType", 1);
        b.put("remark", "仿真：住院记账");
        return http.post("/charge/feeRecord/book", cashier.token(), b.toString());
    }

    private String bookOrErr(RoleSession cashier, Placement p, int itemType, String itemName,
                             BigDecimal price, BigDecimal quantity, long sourceId) {
        CallResult r = book(cashier, p, itemType, itemName, price, quantity, sourceId);
        return r.bizCode() == 200 ? null : "记账失败 " + r.bizCode() + " " + r.message();
    }

    private String prepay(RoleSession cashier, long admissionId, int type, BigDecimal amount, String remark) {
        ObjectNode b = http.mapper().createObjectNode();
        b.put("admissionId", admissionId);
        b.put("prepayType", type);
        b.put("amount", amount);
        b.put("payMethod", 1);
        b.put("remark", remark);
        CallResult r = http.post("/charge/inpatient/account/prepay/save", cashier.token(), b.toString());
        return r.bizCode() == 200 ? null : r.message();
    }

    private BigDecimal balance(RoleSession cashier, long admissionId) {
        CallResult r = http.get("/charge/inpatient/account/prepay/balance?admissionId=" + admissionId, cashier.token());
        if (r.bizCode() != 200) {
            return BigDecimal.ZERO;
        }
        return new BigDecimal(r.data().path("balance").asText("0"));
    }

    private CallResult pay(RoleSession cashier, long billId, BigDecimal amount) {
        ObjectNode b = http.mapper().createObjectNode();
        b.put("billId", billId);
        b.put("sourceType", 1);
        b.put("requestId", UUID.randomUUID().toString());
        ObjectNode item = b.putArray("items").addObject();
        item.put("payMethod", 1);
        item.put("amount", amount);
        return http.post("/charge/settlementBill/pay", cashier.token(), b.toString());
    }

    private int billStatus(RoleSession cashier, long billId) {
        CallResult r = http.get("/charge/settlementBill/getDetailById?id=" + billId, cashier.token());
        return r.bizCode() == 200 ? r.data().path("billStatus").asInt(0) : 0;
    }

    private BigDecimal paidAmount(RoleSession cashier, long billId) {
        CallResult r = http.get("/charge/settlementBill/getDetailById?id=" + billId, cashier.token());
        return r.bizCode() == 200 ? new BigDecimal(r.data().path("paidAmount").asText("0")) : BigDecimal.ZERO;
    }

    private long recentPaidInpatientBill(RoleSession cashier) {
        ObjectNode q = http.mapper().createObjectNode();
        q.put("encounterType", 2);
        q.put("pageNum", 1);
        q.put("pageSize", 30);
        CallResult r = http.post("/charge/settlementBill/listPage", cashier.token(), q.toString());
        if (r.bizCode() != 200) {
            return 0;
        }
        for (JsonNode n : r.data().path("records")) {
            // 统筹后实收为 0 的账单开不出票，得挑一张患者真掏过钱的
            if (n.path("billStatus").asInt(0) == 3
                    && new BigDecimal(n.path("paidAmount").asText("0")).signum() > 0) {
                return n.path("id").asLong();
            }
        }
        return 0;
    }

    private long recentDischargeBill(RoleSession any) {
        ObjectNode q = http.mapper().createObjectNode();
        q.put("encounterType", 2);
        q.put("pageNum", 1);
        q.put("pageSize", 30);
        CallResult r = http.post("/charge/settlementBill/listPage", any.token(), q.toString());
        if (r.bizCode() != 200) {
            return 0;
        }
        for (JsonNode n : r.data().path("records")) {
            if (n.path("billType").asInt(0) == 4) {
                return n.path("id").asLong();
            }
        }
        return 0;
    }

    private long findInvoice(RoleSession cashier, long billId, int status) {
        ObjectNode q = http.mapper().createObjectNode();
        q.put("billId", billId);
        q.put("invoiceStatus", status);
        q.put("pageNum", 1);
        q.put("pageSize", 10);
        CallResult r = http.post("/charge/invoice/listPage", cashier.token(), q.toString());
        if (r.bizCode() == 200) {
            for (JsonNode n : r.data().path("records")) {
                if (n.path("billId").asLong() == billId) {
                    return n.path("id").asLong();
                }
            }
        }
        return 0;
    }

    private String settleAndDischarge(Placement p, int settleMode) {
        RoleSession cashier = pool.one("cashier");
        if (cashier != null) {
            ObjectNode settle = http.mapper().createObjectNode();
            settle.put("admissionId", p.admissionId);
            settle.put("settleMode", settleMode);
            settle.put("remark", "仿真：用例收尾（出院前结清）");
            // 没有费用行时结算会拒，这不是收尾失败，后面照样要出院释放床位
            http.post("/charge/inpatient/account/settlement/settle", cashier.token(), settle.toString());
        }
        return discharge(p);
    }

    private String discharge(Placement p) {
        // 出院评估只能由「患者主管医生」签，主管医生就是当初收他入院的那位；
        // 另抓一个医生会撞 500「只有患者主管医生或科主任可以签出院评估」
        RoleSession doctor = p.doctor != null ? p.doctor : doc();
        if (doctor == null) {
            return "缺医生账号，办不了解除";
        }
        // 先落病案首页再出院：没有首页的出院记录，DRG 分组和按病种付费都取不到数据，
        // 这也是之前 DRG 结果一直停在种子数据上的原因
        ObjectNode sum = http.mapper().createObjectNode();
        sum.put("admissionId", p.admissionId);
        sum.put("ageUnit", 1);
        sum.put("admitWay", 1);
        sum.put("dischargeWay", 1);
        sum.put("isRescue", 0);
        sum.put("isCritical", 0);
        sum.put("bedAmount", 750);
        sum.put("examAmount", 750);
        ObjectNode diag = sum.putArray("diagnoses").addObject();
        diag.put("diagType", 1);
        diag.put("icdCode", "I60.000");
        diag.put("icdName", "脑出血");
        diag.put("admitCondition", 1);
        diag.put("ccLevel", "NONE");
        diag.put("diagnosisBasis", "仿真：头颅 CT 提示基底节区出血");
        // 建首页那一路只把「入院诊断」拷成主诊断；入院时没填诊断编码，首页的
        // main_diagnosis_code 就是空，DRG 会整行跳过。所以再保存一次走更新路径，
        // 更新路径按 diagType=1 的诊断回写主诊断编码/名称。
        // 病案首页保存挂的是 ipd:inpatient:add，只授给护士/护士长（连超管都没有）；
        // 病区医生和管理员一律 403，所以首页用本科室护理岗写，出院仍由医生办。
        RoleSession head = pool.wardNurseFor(p.deptId);
        if (head == null) {
            head = pool.one("headnurse");
        }
        if (head == null) {
            head = pool.one("nurse");
        }
        String summaryToken = head != null ? head.token() : p.doctorToken;
        CallResult s1 = http.post("/patient/inpatient/summary/save", summaryToken, sum.toString());
        String summaryErr = s1.bizCode() == 200 ? null : "病案首页保存失败 " + s1.bizCode() + " " + s1.message();
        http.post("/patient/inpatient/summary/save", summaryToken, sum.toString());
        // 出院前先把三测补齐：评估标准要「生命体征稳定 2 天」，没有记录医生签不下来
        if (head != null && p.admitTime != null) {
            String vitalErr = fillVitals(head, p.admissionId, p.admitTime);
            if (vitalErr != null) {
                return vitalErr;
            }
        }
        // 出院前先签评估单：HIS 只认医生签过字的那张，护理岗和管理员都绕不过去
        String assessErr = signDischargeAssessment(doctor, p.admissionId);
        if (assessErr != null) {
            return assessErr;
        }
        ObjectNode dis = http.mapper().createObjectNode();
        dis.put("admissionId", p.admissionId);
        dis.put("dischargeTime", LocalDateTime.now().format(TS));
        dis.put("dischargeDoctorId", doctor.employeeId());
        dis.put("dischargeWay", 1);
        dis.put("dischargeDiagnosis", WardDiagnosis.dischargeName(p.diagnosisName));
        dis.put("dischargeSummary", "仿真：抗感染治疗后体温正常，准予出院。");
        CallResult d = http.post("/patient/inpatient/discharge", p.doctorToken, dis.toString());
        if (d.bizCode() != 200) {
            return "出院失败 " + d.bizCode() + " " + d.message();
        }
        return summaryErr;
    }

    /**
     * 三测单：入院当天起每天 08/14/20 各一次，体温、脉搏、血压、血氧都落在正常区间。
     * 出院评估按这些点判「生命体征稳定」，缺记录就会被挡在签字前。
     */
    private String fillVitals(RoleSession nurse, long admissionId, LocalDateTime admitAt) {
        LocalDateTime now = LocalDateTime.now();
        for (int d = 0; d < 3; d++) {
            for (int s = 0; s < 3; s++) {
                LocalDateTime at = admitAt.toLocalDate().plusDays(d).atTime(8 + s * 6, 10);
                if (at.isBefore(admitAt) || at.isAfter(now)) {
                    continue;
                }
                ObjectNode body = http.mapper().createObjectNode();
                body.put("admissionId", admissionId);
                body.put("nursingType", 1);
                body.put("measureTime", at.format(ISO_TS));
                body.put("shift", s + 1);
                body.put("temperature", 36.5 + (s == 1 ? 0.3 : 0.0));
                body.put("pulse", 76 + s);
                body.put("respiration", 18);
                body.put("systolicPressure", 118 + s);
                body.put("diastolicPressure", 74 + s);
                body.put("spo2", 98);
                body.put("remark", "仿真：三测单");
                CallResult r = http.post("/patient/inpatient/nursing/save", nurse.token(), body.toString());
                if (r.bizCode() == 200 || (r.message() != null && r.message().contains("已存在"))) {
                    continue;
                }
                // 落不了三测 = 出院标准永远差一天，原因要带出去，不能静默吞掉
                return "三测单录入失败 " + r.bizCode() + " " + r.message();
            }
        }
        return null;
    }

    /**
     * 出院评估单：草稿 → 医生确认标准项 → 签名。
     *
     * <p>HIS 办理出院前会查这张已签的评估单，没有就 500——“主治说可以出院”不算数。
     * 这一步只能由医生做，护理岗和管理员都签不了，所以放在出院之前。
     */
    private String signDischargeAssessment(RoleSession doctor, long admissionId) {
        CallResult draft = http.post(
                "/patient/inpatient/discharge/assessment/draft?admissionId=" + admissionId,
                doctor.token(), "{}");
        if (draft.bizCode() != 200) {
            return "出院评估草稿取不到 " + draft.bizCode() + " " + draft.message();
        }
        ArrayNode items = http.mapper().createArrayNode();
        for (JsonNode it : draft.data().path("items")) {
            ObjectNode copy = it.deepCopy();
            if (!copy.has("met") || copy.path("met").isNull()) {
                copy.put("met", true);
                copy.put("evidence", copy.path("evidence").asText("") + "；医生临床确认");
            }
            if (copy.path("isRequired").asInt(0) == 1 && !copy.path("met").asBoolean(false)) {
                return "出院标准未达标：" + copy.path("name").asText("");
            }
            items.add(copy);
        }
        ObjectNode save = http.mapper().createObjectNode();
        save.put("admissionId", admissionId);
        save.put("conclusion", 1);
        save.put("conclusionNote", "症状缓解、体征平稳，符合出院标准");
        save.put("itemsJson", items.toString());
        // HIS 只认「签名 = 当前登录医师姓名」，带仿真前缀或时间戳一律 500
        save.put("signature", doctor.realName());
        CallResult sign = http.post("/patient/inpatient/discharge/assessment/save", doctor.token(), save.toString());
        return sign.bizCode() == 200 ? null
                : "出院评估签署失败 " + sign.bizCode() + " " + sign.message();
    }

    private RoleSession doc() {
        // 住院一日用的是病区医生（doctor），呼吸科 respdoc 没授入院权限，排前面会直接 403
        RoleSession d = pool.one("doctor");
        return d != null ? d : pool.one("respdoc");
    }

    private Map<String, Object> guard(String name, String expected, Probe probe) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("expected", expected);
        try {
            long t0 = System.currentTimeMillis();
            String err = probe.run();
            boolean pass = err == null || (err != null && err.startsWith("NOTE:"));
            m.put("pass", pass);
            m.put("detail", err == null ? "符合预期" : (err.startsWith("NOTE:") ? err.substring(5) : err));
            m.put("costMs", System.currentTimeMillis() - t0);
        } catch (Exception e) {
            m.put("pass", false);
            m.put("detail", "异常：" + e.getMessage());
        }
        return m;
    }

    private static long parseLong(String v) {
        try {
            return Long.parseLong(v);
        } catch (Exception e) {
            return 0;
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private interface Probe {
        String run();
    }

    /** 一次造数：患者 + 入院 + 床位，后续用例只认这里的入院ID。 */
    private static final class Placement {
        long patientId;
        String patientName = "";
        String patientNo = "";
        long admissionId;
        long wardId;
        long bedId;
        LocalDateTime admitTime;
        String diagnosisName = "";
        long deptId;
        long doctorId;
        String doctorToken = "";
        /**
         * 收治本人的医生会话。出院评估只许主管医生签，签名还得等于登录人姓名，
         * 所以出院必须落回这位，不能另抓一个医生顶签。
         */
        RoleSession doctor;
    }
}
