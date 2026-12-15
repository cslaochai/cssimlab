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
 * 收单流量：仿真器扮演商户，直接调 chaipay 建单并付款。
 *
 * <p>下单走运营代客下单（{@code POST /api/chaipay/precreate}）——平台 2026-12 把
 * {@code POST /api/payments} 收成 denyAll 之后，这是唯一还能建 PaymentIntent 的入口；
 * 付款走开放平台的 {@code /openapi/chaipay/trade/fastpay}，和收银台上买家点「确认付款」同一条路。
 * 平台自己的风控、锁汇、账本、清算批照常跑，落的是真单，不是往库里塞假数据。
 *
 * <p>两条线一起造：
 * <ul>
 *   <li>跨境单：境外买家（美卡、欧卡、香港、东南亚钱包）付给平台商户；</li>
 *   <li>国内本币单：CN 通道 + 境内商户 + CNY，图上就是从全国各地飞向北京。</li>
 * </ul>
 *
 * <p>国内这半边得造，不能只靠 HIS：HIS 是长沙一家医院，收费台扫码只会产出一条「长沙 → 北京」，
 * 全国城市的本地收单没有别的入口，仿真器不补就是空的。
 *
 * <p>币种与国家都从真实可用通道反推：通道支持什么就造什么，
 * 造出平台压根路由不了的组合只会得到一堆失败单。
 */
@Service
public class PayFlowTrafficService {

    private static final Logger log = LoggerFactory.getLogger(PayFlowTrafficService.class);
    private static final DateTimeFormatter ORDER_DAY = DateTimeFormatter.ofPattern("yyMMdd");
    /** 代客下单必须带的人工原因头：运营补偿口子要求每个单都能追溯是谁、为什么下的。 */
    private static final String OPS_HEADER = "X-Ops-Reason";
    private static final String OPS_REASON = "simlab pay-flow traffic seed";

    /**
     * 一条收单配方：商户 + 国家 + 币种 + 金额区间（最小单位）。
     *
     * <p>商户决定结算币种（跨境单会走锁汇），国家/币种必须落在某条可用通道的覆盖范围内，
     * 否则路由直接没候选。金额压在 5000 单位以内，避开风控的强制升验档，
     * 否则每笔都挂 3DS，请不了款也就进不了流向图。
     *
     * <p>{@code merchantNo} 为 null 表示「每笔现挑一家境内商户」：境内配方绑死商户，
     * 所有单就只从一个城市出发，国内图永远是那一条线。
     */
    private record Recipe(String merchantNo, String country, String currency, String method,
                          long minMinor, long maxMinor) {
    }

    /**
     * 内置兜底配方：境外买家覆盖 11 个国家和地区。
     *
     * <p>国内本币组合这里不放：它必须配境内商户号，而商户是进件出来的，
     * 静态表编不出来。台账可用时由 {@link #loadRecipesFromLedger()} 从真实通道 × 商户生成。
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
     * 清算批的会话：跑批要 settlement:run，只有财务专员有，收单账号没有。
     * 两个岗位两个会话，别拿一个账号去凑两边的权限。
     */
    private final ChaipayConsoleSession settleSession;
    /**
     * 台账会话：只读商户和通道，归审计只读岗位。
     *
     * <p>收单账号是运营专员，只有 merchant:view 没有 channel:view，拿它拉
     * {@code /api/channels} 直接 403；台账一断，配方只能退回内置兜底表，
     * 那张表里没有境内商户组合，国内本币单就一笔也造不出来。
     */
    private final ChaipayConsoleSession ledgerSession;
    /**
     * 台账驱动的配方：商户、国家、币种、支付方式全部来自平台真实数据。
     * 上面那张静态表只作兜底——真实商户是进件出来的，仿真不该自己编商户号。
     */
    private volatile List<Recipe> liveRecipes = List.of();
    /** 台账里生效的境内商户号：国内本币单每笔现挑一家，城市才铺得开 */
    private volatile List<String> domesticMerchants = List.of();
    private volatile LocalDateTime ledgerAt;
    private volatile String ledgerError;
    private volatile int ledgerMerchants;
    private volatile int ledgerChannels;
    private final ReentrantLock lock = new ReentrantLock();
    /** 国内配额没用完的小数部分，带到下一批继续算（误差扩散），保证长期占比准确。 */
    private double domesticCarry;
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
        this.settleSession = http == null ? null : new ChaipayConsoleSession(http,
                props.getPayFlow().getSettleUsername(), props.getPayFlow().getSettlePassword());
        this.ledgerSession = http == null ? null : new ChaipayConsoleSession(http,
                props.getPayFlow().getLedgerUsername(), props.getPayFlow().getLedgerPassword());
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
        return authed(session, path, body, null, null);
    }

    /**
     * 带额外请求头的版本：代客下单要求 X-Ops-Reason（人工下单原因，事后可追），
     * 头值只能是 ASCII，中文会直接被 JDK 的 HttpRequest 拒发。
     */
    private CallResult authed(String path, String body, String headerName, String headerValue) {
        return authed(session, path, body, headerName, headerValue);
    }

    /**
     * 指定会话调运营台接口：收单走运营专员令牌，跑批走财务专员令牌。
     * 401 说明令牌被清（平台重启、过期、踢下线），作废重登一次再试。
     */
    private CallResult authed(ChaipayConsoleSession who, String path, String body,
                              String headerName, String headerValue) {
        try {
            CallResult resp = headerName == null
                    ? http.post(path, who.token(), body)
                    : http.post(path, who.token(), body, headerName, headerValue);
            if (resp.transportOk() && resp.bizCode() == 401) {
                who.invalidate();
                resp = headerName == null
                        ? http.post(path, who.token(), body)
                        : http.post(path, who.token(), body, headerName, headerValue);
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
            // 一批里按 domestic-ratio 拆：先造国内本币（境内商户收境内买家），余下的才是跨境。
            // 国内池为空（台账没开 CN 通道或没有境内商户）就整批走跨境，不至于空转。
            List<Recipe> domestic = domesticPool();
            double ratio = Math.min(1.0, Math.max(0.0, props.getPayFlow().getDomesticRatio()));
            // 配额按「误差扩散」算，不按四舍五入：batch=1 时 round(0.65) 会固定成 1 笔，
            // 跨境单直接归零；把余数带到下一批，长期占比才真的等于 domestic-ratio
            int quota = 0;
            if (!domestic.isEmpty()) {
                domesticCarry += batch * ratio;
                quota = (int) domesticCarry;
                domesticCarry -= quota;
            }
            int ok = 0;
            int wait = 0;
            int bad = 0;
            long start = System.currentTimeMillis();
            for (int i = 0; i < batch; i++) {
                int state = place(i < quota ? pickFrom(domestic) : pick());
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
            out.put("domestic", quota);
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
        // 用的是哪个岗位账号：权限不够时看板要能看出是账号问题还是平台问题
        out.put("operator", session == null ? null : session.username());
        out.put("settleOperator", settleSession == null ? null : settleSession.username());
        out.put("ledgerOperator", ledgerSession == null ? null : ledgerSession.username());
        // 台账口径：配方是不是来自平台真实商户/通道，一眼能看出来
        out.put("ledgerMerchants", ledgerMerchants);
        out.put("domesticMerchants", domesticMerchants.size());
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
        CallResult resp = authed(settleSession, "/api/settlements/run", "{}", null, null);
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
        return pickFrom(pool);
    }

    private static Recipe pickFrom(List<Recipe> pool) {
        return pool.get(ThreadLocalRandom.current().nextInt(pool.size()));
    }

    /**
     * 国内本币收单池：台账里「国家 = CN」的组合，全部配境内商户（merchantNo 为 null）。
     *
     * <p>本币优先：CN 通道只开了银联一条，支持的币种是 CNY 和 USD，
     * 要是抽到 USD 那批，国内图上就变成美元单在飞，和「本币流转」的口径对不上。
     */
    private List<Recipe> domesticPool() {
        if (domesticMerchants.isEmpty()) {
            return List.of();
        }
        List<Recipe> pool = liveRecipes.isEmpty() ? RECIPES : liveRecipes;
        List<Recipe> local = new ArrayList<>();
        List<Recipe> other = new ArrayList<>();
        for (Recipe r : pool) {
            if (!"CN".equals(r.country())) {
                continue;
            }
            if ("CNY".equals(r.currency())) {
                local.add(r);
            } else {
                other.add(r);
            }
        }
        return local.isEmpty() ? other : local;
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
        String token = ledgerSession.token();
        // 铺底商户两万多家，默认只回 100 条；放宽到接口上限，国内商户的城市才铺得开
        CallResult merchantResp = http.get("/api/merchants?limit=500", token);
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
        List<String> cnMerchants = new ArrayList<>();
        for (var node : merchantResp.data()) {
            if (!"ACTIVE".equals(node.path("status").asText(""))) {
                continue;
            }
            String no = node.path("merchantNo").asText("");
            if (no.isBlank()) {
                continue;
            }
            merchants.add(no);
            // 境内主体单独留一份：国内本币单必须落到 CN 商户，
            // chaipay 图上按商户名取城市，商户是境外主体就飞不出全国各地的线
            if ("CN".equals(node.path("country").asText(""))) {
                cnMerchants.add(no);
            }
        }
        domesticMerchants = List.copyOf(cnMerchants);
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
                    // 境内组合不绑死商户：每笔现挑一家 CN 商户，城市才铺得开；
                    // 境外组合还是从商户池里轮流分，一个商户不至于被几千笔单压死
                    String merchantNo = "CN".equals(country) && !cnMerchants.isEmpty()
                            ? null
                            : merchants.get(merchantCursor++ % merchants.size());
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

    /** @return 1=已收款 2=等买家付款 0=失败 */
    private int place(Recipe recipe) {
        // 境内配方是「哪家境内商户都行」：现挑一家，订单就散到不同城市的商户上
        String merchantNo = recipe.merchantNo();
        if (merchantNo == null) {
            List<String> pool = domesticMerchants;
            if (pool.isEmpty()) {
                lastError = "台账里没有生效的境内商户，国内本币单造不出来";
                return 0;
            }
            merchantNo = pool.get(ThreadLocalRandom.current().nextInt(pool.size()));
        }
        long amountMinor = ThreadLocalRandom.current().nextLong(recipe.minMinor(), recipe.maxMinor() + 1);
        // 最小单位是整数，按 10 取整只是让金额看起来像人出的价，不影响账务
        amountMinor = Math.max(recipe.minMinor(), amountMinor / 10 * 10);

        // 订单号按业务习惯出：SO + 年月日 + 当日流水，别丢一长串时间戳进去
        String orderNo = "SO" + LocalDateTime.now().format(ORDER_DAY)
                + "-" + String.format("%05d", seq.incrementAndGet());
        ObjectNode req = http.mapper().createObjectNode();
        req.put("merchantNo", merchantNo);
        req.put("orderNo", orderNo);
        req.put("amountMinor", amountMinor);
        req.put("currency", recipe.currency());
        req.put("country", recipe.country());
        req.put("subject", "仿真：收单流量 " + recipe.country() + "/" + recipe.currency());

        // 建单：2026-12 那版安全配置把 POST /api/payments 设成了 denyAll，
        // 平台的建单只剩「代客下单」一个口。它经 PaymentProductPort 真建 PaymentIntent
        // 再向开放网关要码，落库和商户真实下单同一条路，不是往表里塞假数据。
        CallResult created = authed("/api/chaipay/precreate", req.toString(), OPS_HEADER, OPS_REASON);
        if (!created.transportOk()) {
            lastError = "chaipay 连不上：" + created.message();
            log.warn("收单建单失败 orderNo={} 原因={}", orderNo, created.message());
            return 0;
        }
        if (created.bizCode() != 200) {
            lastError = "chaipay 拒绝：" + created.message();
            log.warn("收单建单被拒 orderNo={} 原因={}", orderNo, created.message());
            return 0;
        }
        String intentNo = created.data().path("intentNo").asText("");
        if (intentNo.isBlank()) {
            lastError = "建单没有返回支付意图号";
            return 0;
        }

        // 付款：买家在收银台点「确认付款」的那一跳，开放平台按商户订单号对齐，不校验商户签名。
        // 真人这一步要一两秒（扫码 → 选卡/钱包 → 确认），仿真器替他把时间等出来；
        // 平台那条链路的「受理/风控/锁汇」与「授权/入账/申报」才会天然隔开，
        // 而不是建单到入账一百多毫秒全跑完——那个节奏假在仿真器，不在平台。
        waitBuyerPay();
        CallResult paid = http.postForm("/openapi/chaipay/trade/fastpay?out_trade_no=" + intentNo
                + "&buyer_id=" + buyerId(), "");
        if (!paid.transportOk()) {
            lastError = "买家付款没送达：" + paid.message();
            log.warn("收单付款失败 orderNo={} 原因={}", orderNo, paid.message());
            return 0;
        }
        if (paid.bizCode() != 10000) {
            lastError = "买家付款被拒：" + paid.message();
            log.warn("收单付款被拒 orderNo={} 原因={}", orderNo, paid.message());
            return 0;
        }

        // 到账：通知是异步的，这里主动查一次把「已付未入账」当场收敛成 CAPTURED，
        // 否则这笔钱到不了清算批，账单页也就看不见
        CallResult detail = http.get("/api/chaipay/" + intentNo + "/query", session.token());
        String status = detail.bizCode() == 200
                ? detail.data().path("intentStatus").asText("")
                : created.data().path("intentStatus").asText("");
        lastError = null;
        return switch (status) {
            case "CAPTURED", "PARTIALLY_REFUNDED", "REFUNDED" -> 1;
            case "AUTHORIZING", "AUTHORIZED", "CREATED" -> 2;
            default -> {
                lastError = "单笔失败：" + status;
                yield 0;
            }
        };
    }

    /** 买家号按境外钱包/卡组织的习惯出，同一买家不重复用同一串，图和明细都能看出是散客 */
    private static String buyerId() {
        return "2088" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
    }

    /**
     * 买家付款前的停留时间。
     *
     * <p>建单之后、付款之前停一下：这一步是「人在收银台上操作」，不是平台处理。
     * 停多长可配（cs-sim.pay-flow.buyer-pay-min-ms / max-ms），因为一批几笔是串着付的，
     * 留得太长会顶到下一批的 tick，收单量会掉。
     */
    private void waitBuyerPay() {
        int min = Math.max(0, props.getPayFlow().getBuyerPayMinMs());
        int max = Math.max(min, props.getPayFlow().getBuyerPayMaxMs());
        int ms = min == max ? min : ThreadLocalRandom.current().nextInt(min, max + 1);
        if (ms <= 0) {
            return;
        }
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @PreDestroy
    public void close() {
        if (http != null) {
            http.close();
        }
    }
}