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
import java.util.ArrayList;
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
    /** 运营台接口要 JWT；没令牌时下单直接 401，和「没在调用」在现象上看不出区别。 */
    private final ChaipayConsoleSession session;
    /**
     * 台账驱动的配方：商户、国家、币种、支付方式全部来自平台真实数据。
     * 上面那张静态表只作兜底——真实商户是进件出来的，仿真不该自己编商户号。
     */
    private volatile List<Recipe> liveRecipes = List.of();
    private volatile LocalDateTime ledgerAt;
    private volatile String ledgerError;
    private volatile int ledgerMerchants;
    private volatile int ledgerChannels;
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
        this.session = http == null ? null : new ChaipayConsoleSession(http,
                props.getPayFlow().getUsername(), props.getPayFlow().getPassword());
    }

    public boolean enabled() {
        return http != null;
    }

    /**
     * 带令牌调运营台接口；401 说明令牌被清（平台重启、过期、踢下线），重登一次再试。
     *
     * <p>登录失败按传输失败返回，调用方的告警口径不变——「连不上」和「没权限」在
     * 看板上是两件事，不能混成一条。
     */
    private CallResult authed(String path, String body) {
        try {
            CallResult resp = http.post(path, session.token(), body);
            if (resp.transportOk() && resp.bizCode() == 401) {
                session.invalidate();
                resp = http.post(path, session.token(), body);
            }
            return resp;
        } catch (IllegalStateException e) {
            return new CallResult(0, e.getMessage(), null, 0L);
        }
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
            refreshLedger();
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
        // 台账口径：配方是不是来自平台真实商户/通道，一眼能看出来
        out.put("ledgerMerchants", ledgerMerchants);
        out.put("ledgerChannels", ledgerChannels);
        out.put("recipes", liveRecipes.isEmpty() ? RECIPES.size() : liveRecipes.size());
        out.put("recipesFrom", liveRecipes.isEmpty() ? "内置兜底" : "平台台账");
        out.put("ledgerAt", ledgerAt);
        out.put("ledgerError", ledgerError);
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
        CallResult resp = authed("/api/settlements/run", "{}");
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
        List<Recipe> pool = liveRecipes;
        if (pool.isEmpty()) {
            pool = RECIPES;
        }
        return pool.get(ThreadLocalRandom.current().nextInt(pool.size()));
    }

    // ------------------------------------------------------------------ 台账

    /**
     * 拉一次平台台账，换成可下单的组合。10 分钟刷新一次：商户被冻结、通道被熔断，
     * 下一轮就从池子里消失，不会一直往死路上撞。
     */
    private void refreshLedger() {
        if (!liveRecipes.isEmpty() && ledgerAt != null
                && ledgerAt.plusMinutes(10).isAfter(LocalDateTime.now())) {
            return;
        }
        try {
            List<Recipe> loaded = loadRecipesFromLedger();
            if (loaded.isEmpty()) {
                ledgerError = "台账里没有可下单的组合（商户未生效或通道不可路由）";
                return;
            }
            liveRecipes = loaded;
            ledgerAt = LocalDateTime.now();
            ledgerError = null;
        } catch (IllegalStateException e) {
            // 拉不到不影响出货：留上一轮的结果，首次失败就退回内置配方
            ledgerError = e.getMessage();
        }
    }

    /**
     * 组合 = 可用通道覆盖的「国家 × 币种 × 支付方式」× 随机一家生效商户。
     *
     * <p>支付方式由通道类型决定，不再手写：卡组织收单出 CARD、本地钱包出 WALLET、
     * 银行通道出 BANK。通道支持什么就只造什么，路由不会因为没候选白丢单。
     */
    private List<Recipe> loadRecipesFromLedger() {
        String token = session.token();
        CallResult merchantResp = http.get("/api/merchants", token);
        if (!merchantResp.transportOk()) {
            throw new IllegalStateException("拉商户台账失败：" + merchantResp.message());
        }
        if (merchantResp.bizCode() != 200) {
            throw new IllegalStateException("拉商户台账被拒：" + merchantResp.message());
        }
        CallResult channelResp = http.get("/api/channels", token);
        if (!channelResp.transportOk() || channelResp.bizCode() != 200) {
            throw new IllegalStateException("拉通道台账失败：" + channelResp.message());
        }

        List<String> merchants = new ArrayList<>();
        for (var node : merchantResp.data()) {
            if (!"ACTIVE".equals(node.path("status").asText(""))) {
                continue;
            }
            String no = node.path("merchantNo").asText("");
            if (!no.isBlank()) {
                merchants.add(no);
            }
        }
        if (merchants.isEmpty()) {
            return List.of();
        }
        // 铺底一千多家，全用没意义还会把流量摊薄到看不见；挑一批代表，定期换
        java.util.Collections.shuffle(merchants, new java.util.Random());

        List<Recipe> recipes = new ArrayList<>();
        var seen = new java.util.HashSet<String>();
        // 先扫一遍拿到平台已知的国家/币种走廊：通道写 * 表示全球通吃，
        // 但交易报文里的 country 必须是真国家码，拿 * 下单只会喂进一条假走廊
        var knownCountries = new java.util.LinkedHashSet<String>();
        var knownCurrencies = new java.util.LinkedHashSet<String>();
        for (var ch : channelResp.data()) {
            knownCountries.addAll(codes(ch.path("supportedCountries").asText("")));
            knownCurrencies.addAll(codes(ch.path("supportedCurrencies").asText("")));
        }
        knownCountries.remove("*");
        knownCurrencies.remove("*");

        int channels = 0;
        int merchantCursor = 0;
        for (var ch : channelResp.data()) {
            if (!"ACTIVE".equals(ch.path("status").asText(""))) {
                continue;
            }
            if (!ch.path("routable").asBoolean(true) || ch.path("circuitOpen").asBoolean(false)) {
                continue;
            }
            String method = switch (ch.path("type").asText("")) {
                case "CARD_ACQUIRER" -> "CARD";
                case "LOCAL_WALLET" -> "WALLET";
                case "BANK_RAIL" -> "BANK";
                default -> "";
            };
            if (method.isEmpty()) {
                continue;
            }
            channels++;
            List<String> countries = codes(ch.path("supportedCountries").asText(""));
            List<String> currencies = codes(ch.path("supportedCurrencies").asText(""));
            if (countries.contains("*")) {
                countries = new ArrayList<>(knownCountries);
            }
            if (currencies.contains("*")) {
                currencies = new ArrayList<>(knownCurrencies);
            }
            for (String country : countries) {
                for (String currency : currencies) {
                    if (!seen.add(country + "|" + currency + "|" + method)) {
                        continue;
                    }
                    long[] range = amountRange(currency);
                    String merchantNo = merchants.get(merchantCursor++ % merchants.size());
                    recipes.add(new Recipe(merchantNo, country, currency, method, range[0], range[1]));
                }
            }
        }
        ledgerMerchants = merchants.size();
        ledgerChannels = channels;
        return recipes;
    }

    /** 逗号分隔的国家码/币种码，去空去重，统一大写。 */
    private static List<String> codes(String csv) {
        if (csv == null || csv.isBlank()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String part : csv.split(",")) {
            String code = part.trim().toUpperCase();
            if (!code.isEmpty()) {
                out.add(code);
            }
        }
        return out;
    }

    /**
     * 金额区间按币种小数位算：10~500 个主单位，换算成最小单位。
     *
     * <p>压在 500 以内是为了避开风控的强制升验档，否则每笔都挂 3DS，请不了款
     * 也就进不了流向图。零小数位币种（日元、韩元）给 1,000~50,000。
     */
    private static long[] amountRange(String currency) {
        int exp;
        try {
            exp = java.util.Currency.getInstance(currency).getDefaultFractionDigits();
        } catch (IllegalArgumentException e) {
            exp = 2;
        }
        if (exp <= 0) {
            return new long[]{1_000L, 50_000L};
        }
        long unit = 1L;
        for (int i = 0; i < exp; i++) {
            unit *= 10L;
        }
        return new long[]{10L * unit, 500L * unit};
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

        CallResult resp = authed("/api/payments", req.toString());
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