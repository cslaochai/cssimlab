package com.cs.simlab.web;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 收单流量：仿真器扮演境外商户，直接调 chaipay 的收单接口下单。
 *
 * <p>HIS 是本地医院，只做国内本币收款；跨境这部分没有别的入口，
 * 只能由仿真器站在商户侧调 {@code POST /api/payments}，走平台真实的
 * 「下单 → 风控 → 路由选通道 → 授权 → 请款」链路。落库的是 PaymentIntent，
 * 和运营台手工点的用例同一条路，不是往库里塞假数据。
 *
 * <p>币种与国家都从真实可用通道反推：通道支持什么就造什么，
 * 造出平台压根路由不了的组合只会得到一堆失败单。
 */
@Service
public class PayFlowTrafficService {

    private static final Logger log = LoggerFactory.getLogger(PayFlowTrafficService.class);
    private static final DateTimeFormatter ORDER_DAY = DateTimeFormatter.ofPattern("yyMMdd");

    /**
     * 一条收单配方：商户 + 国家 + 币种 + 金额区间（最小单位）。
     *
     * <p>商户决定结算币种（跨境单会走锁汇），国家/币种必须落在某条可用通道的覆盖范围内，
     * 否则路由直接没候选。金额压在 5000 单位以内，避开风控的强制升验档，
     * 否则每笔都挂 3DS，请不了款也就进不了流向图。
     */
    private record Recipe(String merchantNo, String country, String currency, String method,
                          long minMinor, long maxMinor) {
    }

    /**
     * 境外买家：美卡 / 欧卡 / 香港 / 东南亚本地钱包，覆盖 11 个国家和地区。
     *
     * <p>国内本币这半边不在这里造：平台自己的钱包通道没开可路由，
     * 而且本地医院那部分本来就该由 HIS 收费台扫码产生，仿真器再补一笔就成了重复口径。
     */
    private static final List<Recipe> RECIPES = List.of(
            new Recipe("MERUS0001", "US", "USD", "CARD", 1200, 48000),
            new Recipe("MERUS0001", "GB", "GBP", "CARD", 900, 38000),
            new Recipe("MERUS0001", "HK", "HKD", "CARD", 8000, 380000),
            new Recipe("MERUS0001", "JP", "JPY", "CARD", 500, 4800),
            new Recipe("MERUS0001", "AU", "AUD", "CARD", 500, 4500),
            new Recipe("MERUS0001", "CA", "CAD", "CARD", 500, 4500),
            // 这些国家/地区用美元计价走卡组织收单，真实跨境商户里很常见
            new Recipe("MERUS0001", "VN", "USD", "CARD", 1000, 450000),
            new Recipe("MERUS0001", "KR", "USD", "CARD", 1000, 450000),
            new Recipe("MERUS0001", "AE", "USD", "CARD", 1000, 450000),
            new Recipe("MERUS0001", "IN", "USD", "CARD", 1000, 450000),
            new Recipe("MERUS0001", "BR", "USD", "CARD", 1000, 450000),
            new Recipe("MERUS0001", "MX", "USD", "CARD", 1000, 450000),
            new Recipe("MERUS0001", "ZA", "USD", "CARD", 1000, 450000),
            new Recipe("MERUS0001", "TR", "USD", "CARD", 1000, 450000),
            new Recipe("MERUS0001", "SE", "USD", "CARD", 1000, 450000),
            new Recipe("MERUS0001", "PL", "USD", "CARD", 1000, 450000),
            new Recipe("MERUS0001", "DK", "USD", "CARD", 1000, 450000),
            new Recipe("MERUS0001", "NO", "USD", "CARD", 1000, 450000),
            new Recipe("MERUS0001", "CH", "USD", "CARD", 1000, 450000),
            new Recipe("MERUS0001", "SA", "USD", "CARD", 1000, 450000),
            new Recipe("MERCN0001", "DE", "EUR", "CARD", 1000, 120000),
            new Recipe("MERCN0001", "FR", "EUR", "CARD", 1000, 120000),
            new Recipe("MERCN0001", "NL", "EUR", "BANK", 1000, 120000),
            new Recipe("MERCN0001", "ES", "EUR", "CARD", 1000, 90000),
            new Recipe("MERCN0001", "IT", "EUR", "CARD", 1000, 90000),
            new Recipe("MERCN0001", "PT", "EUR", "BANK", 1000, 90000),
            new Recipe("MERCN0001", "BE", "EUR", "BANK", 1000, 90000),
            new Recipe("MERCN0001", "AT", "EUR", "CARD", 1000, 90000),
            new Recipe("MERCN0001", "IE", "EUR", "CARD", 1000, 90000),
            new Recipe("MERCN0001", "FI", "EUR", "BANK", 1000, 90000),
            new Recipe("MERCN0001", "GR", "EUR", "CARD", 1000, 90000),
            new Recipe("MERSG0001", "SG", "SGD", "WALLET", 1500, 450000),
            new Recipe("MERSG0001", "MY", "MYR", "WALLET", 5000, 450000),
            new Recipe("MERSG0001", "TH", "THB", "WALLET", 20000, 180000)
    );

    private final BizSimProperties props;
    private final JsonHttp http;
    private final ReentrantLock lock = new ReentrantLock();
    // 重启后从时间派生一个起点，避免又和当天已经用掉的流水号撞上
    private final AtomicLong seq = new AtomicLong(System.currentTimeMillis() % 90000 + 10000);
    private final AtomicLong sent = new AtomicLong();
    private final AtomicLong captured = new AtomicLong();
    private final AtomicLong pending = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();
    private final AtomicLong settleRuns = new AtomicLong();
    private final AtomicLong settleBatches = new AtomicLong();
    private final AtomicLong settleItems = new AtomicLong();
    private volatile LocalDateTime lastRunAt;
    private volatile LocalDateTime lastSettleAt;
    private volatile String lastError;
    private volatile String lastSettleError;

    public PayFlowTrafficService(BizSimProperties props) {
        this.props = props;
        this.http = props.getPayFlow().isEnabled()
                ? new JsonHttp(props.getPayFlow().getBaseUrl()) : null;
    }

    public boolean enabled() {
        return http != null;
    }

    /**
     * 跑一批收单。{@code count} 为 0 时按配置的批大小。
     */
    public Map<String, Object> runOnce(int count) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (http == null) {
            out.put("code", 503);
            out.put("message", "收单流量已关闭（cs-sim.pay-flow.enabled=false）");
            return out;
        }
        int batch = count > 0 ? Math.min(count, 200) : Math.max(1, props.getPayFlow().getBatchSize());
        if (!lock.tryLock()) {
            out.put("code", 429);
            out.put("message", "上一批还在跑，稍后再试");
            return out;
        }
        try {
            int ok = 0;
            int wait = 0;
            int bad = 0;
            long start = System.currentTimeMillis();
            for (int i = 0; i < batch; i++) {
                int state = place(pick());
                if (state == 1) ok++;
                else if (state == 2) wait++;
                else bad++;
            }
            sent.addAndGet(batch);
            captured.addAndGet(ok);
            pending.addAndGet(wait);
            failed.addAndGet(bad);
            lastRunAt = LocalDateTime.now();
            out.put("code", 200);
            out.put("message", "已下单 " + batch + " 笔");
            out.put("batch", batch);
            out.put("captured", ok);
            out.put("pending", wait);
            out.put("failed", bad);
            out.put("costMs", System.currentTimeMillis() - start);
            return out;
        } finally {
            lock.unlock();
        }
    }

    /** 看板/接口用的运行态：累计下了多少单、请款成功多少、最近一次为什么失败 */
    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", enabled());
        out.put("auto", props.getPayFlow().isAuto());
        out.put("sent", sent.get());
        out.put("captured", captured.get());
        out.put("pending", pending.get());
        out.put("failed", failed.get());
        out.put("lastRunAt", lastRunAt);
        out.put("lastError", lastError);
        out.put("settleRuns", settleRuns.get());
        out.put("settleBatches", settleBatches.get());
        out.put("settleItems", settleItems.get());
        out.put("lastSettleAt", lastSettleAt);
        out.put("lastSettleError", lastSettleError);
        return out;
    }

    /**
     * 跑一次清算批：调 {@code POST /api/settlements/run}。
     *
     * <p>平台侧只结算「通道已成功、还没结过」的支付尝试，所以隔一段时间跑一次
     * 就是把这段时间新收的钱滚进当天的清算批，重跑不会重复计。
     */
    public Map<String, Object> settleOnce() {
        Map<String, Object> out = new LinkedHashMap<>();
        if (http == null) {
            out.put("code", 503);
            out.put("message", "收单流量已关闭（cs-sim.pay-flow.enabled=false）");
            return out;
        }
        CallResult resp = http.post("/api/settlements/run", null, "{}");
        if (!resp.transportOk()) {
            lastSettleError = "chaipay 连不上：" + resp.message();
            out.put("code", 500);
            out.put("message", lastSettleError);
            return out;
        }
        if (resp.bizCode() != 200) {
            lastSettleError = "清算批被拒：" + resp.message();
            out.put("code", resp.bizCode());
            out.put("message", lastSettleError);
            return out;
        }
        int batch = 0;
        long items = 0;
        if (resp.data() != null && resp.data().isArray()) {
            for (var node : resp.data()) {
                batch++;
                items += node.path("itemCount").asLong(0);
            }
        }
        lastSettleError = null;
        lastSettleAt = LocalDateTime.now();
        settleRuns.incrementAndGet();
        settleBatches.addAndGet(batch);
        settleItems.addAndGet(items);
        out.put("code", 200);
        out.put("message", "清算批 " + batch + " 个，明细 " + items + " 笔");
        out.put("batches", batch);
        out.put("items", items);
        return out;
    }

    private Recipe pick() {
        return RECIPES.get(ThreadLocalRandom.current().nextInt(RECIPES.size()));
    }

    /** @return 1=已请款 2=等买家验证 0=失败 */
    private int place(Recipe recipe) {
        long amountMinor = ThreadLocalRandom.current().nextLong(recipe.minMinor(), recipe.maxMinor() + 1);
        // 最小单位是整数，按 10 取整只是让金额看起来像人出的价，不影响账务
        amountMinor = Math.max(recipe.minMinor(), amountMinor / 10 * 10);

        // 订单号按业务习惯出：SO + 年月日 + 当日流水，别丢一长串时间戳进去
        String orderNo = "SO" + LocalDateTime.now().format(ORDER_DAY)
                + "-" + String.format("%05d", seq.incrementAndGet());
        ObjectNode req = http.mapper().createObjectNode();
        req.put("merchantNo", recipe.merchantNo());
        req.put("orderNo", orderNo);
        req.put("amountMinor", amountMinor);
        req.put("currency", recipe.currency());
        req.put("country", recipe.country());
        req.put("paymentMethod", recipe.method());
        req.put("autoCapture", true);
        req.put("autoRetry", true);

        CallResult resp = http.post("/api/payments", null, req.toString());
        if (!resp.transportOk()) {
            lastError = "chaipay 连不上：" + resp.message();
            log.warn("收单下单失败 orderNo={} 原因={}", orderNo, resp.message());
            return 0;
        }
        if (resp.bizCode() != 200) {
            lastError = "chaipay 拒绝：" + resp.message();
            log.warn("收单下单被拒 orderNo={} 原因={}", orderNo, resp.message());
            return 0;
        }
        String intentStatus = resp.data().path("intent").path("status").asText("");
        lastError = null;
        return switch (intentStatus) {
            case "CAPTURED", "PARTIALLY_REFUNDED", "REFUNDED" -> 1;
            case "AUTHORIZING", "AUTHORIZED", "CREATED" -> 2;
            default -> {
                String reason = resp.data().path("intent").path("failReason").asText(intentStatus);
                lastError = "单笔失败：" + reason;
                yield 0;
            }
        };
    }

    @PreDestroy
    public void close() {
        if (http != null) {
            http.close();
        }
    }
}