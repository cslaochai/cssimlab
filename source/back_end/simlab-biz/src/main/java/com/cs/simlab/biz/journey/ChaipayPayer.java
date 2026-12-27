package com.cs.simlab.biz.journey;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.cs.simlab.common.metric.MetricsRegistry;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * 收费台扫码收款（HIS → chaipay → HIS 入账）的统一动作。
 *
 * <p>门诊缴费、住院中途结算、出院结算共用同一条链路：
 * 收费员在 HIS 按账单出码（{@code /charge/qrPay/create}）→ chaipay 建单 →
 * 买家在 chaipay 模拟付款口付款（{@code /trade/fastpay}）→ HIS 查单兜底入账
 * （{@code /charge/qrPay/queryResult}）。付款事实以 HIS 账单流水为准，出码失败才允许回退现金。
 */
public final class ChaipayPayer {

    private static final Logger log = LoggerFactory.getLogger(ChaipayPayer.class);

    /** 扫码收款结果：码没付出去（可回退现金）/ 已实收且 HIS 已入账 / 已实收但 HIS 未入账（不能补收现金）。 */
    public enum Status {
        FAILED, BOOKED, PAID_UNBOOKED
    }

    public record Outcome(Status status, String payNo, String reason) {
        public boolean booked() {
            return status == Status.BOOKED;
        }
    }

    private final BizSimProperties props;
    private final JsonHttp http;
    private final JsonHttp chaipay;
    private final MetricsRegistry metrics;

    public ChaipayPayer(BizSimProperties props, JsonHttp http, MetricsRegistry metrics) {
        this.props = props;
        this.http = http;
        this.metrics = metrics;
        BizSimProperties.Chaipay cfg = props.getChaipay();
        this.chaipay = cfg != null && cfg.isEnabled() ? new JsonHttp(cfg.getGatewayUrl()) : null;
    }

    /** chaipay 开关打开且配了网关地址才走扫码。 */
    public boolean enabled() {
        return chaipay != null;
    }

    /**
     * 扫码链路没走通时是否允许打现金流水（默认不允许）。
     *
     * <p>不允许时调用方必须把这次缴费判失败：没收到钱就不能推进业务，
     * 更不能由收费员替患者垫一笔现金把账单洗成已收。
     */
    public boolean cashFallback() {
        BizSimProperties.Chaipay cfg = props.getChaipay();
        return cfg != null && cfg.isCashFallback();
    }

    /**
     * 付一张 HIS 结算账单：出码 → chaipay 买家付款 → 轮询 HIS 落账。
     *
     * <p>用商户订单号（HIS 的 payNo = chaipay 的 out_trade_no）对齐，不依赖平台交易号；
     * 回调是异步的，HIS 未收到通知时由查单主动去 chaipay 拉收款事实并补记流水。
     */
    public Outcome payBill(RoleSession cashier, long billId) {
        if (cashier == null) {
            return new Outcome(Status.FAILED, "", "缺收费员会话");
        }
        if (chaipay == null) {
            return new Outcome(Status.FAILED, "", "chaipay 未启用");
        }
        ObjectNode req = http.mapper().createObjectNode();
        req.put("billId", billId);
        CallResult created = timedPost("journey:扫码出码", "/charge/qrPay/create", cashier.token(), req.toString());
        if (created.bizCode() != 200) {
            return new Outcome(Status.FAILED, "", "出码失败：" + created.message());
        }
        String payNo = created.data().path("payNo").asText("");
        if (payNo.isBlank()) {
            return new Outcome(Status.FAILED, "", "出码未返回支付单号");
        }

        CallResult fast = chaipay.post("/trade/fastpay?out_trade_no=" + payNo + "&buyer_id=2088sim", null, "{}");
        String fpCode = fast.body() == null ? "" : fast.body().path("code").asText("");
        boolean fastOk = "10000".equals(fpCode);
        recordFastpay(fast, fastOk);
        if (!fastOk) {
            // 平台报「系统异常」(20000) 时钱可能已经收进平台了，只是应答没回来：
            // 这种单既不能关也不能退现金，交给查单/对账收尾，否则同一张账收两次
            if ("20000".equals(fpCode)) {
                return new Outcome(Status.PAID_UNBOOKED, payNo, "买家付款失败：" + fast.message());
            }
            closeQuietly(cashier, payNo);
            return new Outcome(Status.FAILED, payNo, "买家付款失败：" + fast.message());
        }

        // HIS 对同一张单的渠道查单有 5 秒节流，轮询窗口必须盖过 5 秒，否则第二次查单被节流掉
        int times = Math.max(1, props.getChaipay().getPollTimes());
        ObjectNode query = http.mapper().createObjectNode().put("payNo", payNo);
        for (int i = 0; i < times; i++) {
            CallResult q = timedPost("journey:查支付结果", "/charge/qrPay/queryResult",
                    cashier.token(), query.toString());
            if (q.bizCode() == 200 && q.data().path("payStatus").asInt(0) == 1) {
                return new Outcome(Status.BOOKED, payNo, "");
            }
            pause(400);
        }
        return new Outcome(Status.PAID_UNBOOKED, payNo,
                "扫码已付，HIS 未在 " + (times * 400) + "ms 内落账");
    }

    /** 回读账单还剩多少没付（把退费算回去）；查不到返回 null，调用方按原金额收。 */
    public BigDecimal remainingDue(RoleSession cashier, long billId) {
        CallResult fresh = http.get("/charge/settlementBill/getDetailById?id=" + billId, cashier.token());
        if (fresh.bizCode() != 200) {
            return null;
        }
        BigDecimal p = new BigDecimal(fresh.data().path("payableAmount").asText("0"));
        BigDecimal d = new BigDecimal(fresh.data().path("paidAmount").asText("0"));
        BigDecimal r = new BigDecimal(fresh.data().path("refundAmount").asText("0"));
        return p.subtract(d).add(r);
    }

    /** 扫码链路没走通时的现金兜底（收费台现金收款，payMethod=1）。 */
    public CallResult payCash(RoleSession cashier, long billId, BigDecimal amount) {
        ObjectNode pay = http.mapper().createObjectNode();
        pay.put("billId", billId);
        pay.put("sourceType", 1);
        pay.put("requestId", UUID.randomUUID().toString());
        ObjectNode item = pay.putArray("items").addObject();
        item.put("payMethod", 1);
        item.put("amount", amount);
        return http.post("/charge/settlementBill/pay", cashier.token(), pay.toString());
    }

    /** 关掉一张出码单：付不出去就作废，别让过期码挂在账单上，患者再扫就成重复收款。 */
    private void closeQuietly(RoleSession cashier, String payNo) {
        try {
            ObjectNode req = http.mapper().createObjectNode();
            req.put("payNo", payNo);
            http.post("/charge/qrPay/close", cashier.token(), req.toString());
        } catch (Exception e) {
            log.debug("关闭扫码单 {} 未成功：{}", payNo, e.getMessage());
        }
    }

    private CallResult timedPost(String metricName, String path, String token, String body) {
        CallResult r = http.post(path, token, body);
        if (metrics != null) {
            var stats = metrics.step(metricName);
            if (!r.transportOk()) {
                stats.recordHttp(r.elapsedMs());
            } else if (r.bizCode() == 200) {
                stats.recordOk(r.elapsedMs());
            } else {
                stats.recordBiz(String.valueOf(r.bizCode()), r.elapsedMs());
            }
        }
        return r;
    }

    private void recordFastpay(CallResult fast, boolean ok) {
        if (metrics == null) {
            return;
        }
        var stats = metrics.step("journey:买家付款");
        if (!fast.transportOk()) {
            stats.recordHttp(fast.elapsedMs());
        } else if (ok) {
            stats.recordOk(fast.elapsedMs());
        } else {
            stats.recordBiz(String.valueOf(fast.bizCode()), fast.elapsedMs());
        }
    }

    private void pause(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}