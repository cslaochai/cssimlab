package com.cs.simlab.biz.journey;

import com.cs.simlab.biz.config.BizSimProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 排班异常处置助手：规则表没认出来的错误文案，交给模型判「换账号 / 换人 / 放弃」。
 *
 * <p>为什么值得留这个兜底：HIS 的排班校验是同一件事在不同入参下的不同说法 ——
 * 「时间重叠」「接不上」「已排休息」「不能同时排成上班」「不属于该科室」……
 * 写死关键词，等于把 HIS 的文案风格焊进仿真里，HIS 改一句措辞这里就漏一类。
 * 模型只做一件事：读文案 + 上下文，回一个<b>受限的动作枚举</b>，不生成任何文字给用户。
 *
 * <p>三道闸保证它不添乱：
 * <ol>
 *   <li>只在 {@link RosterGate.Kind#UNKNOWN} 时才问，规则表能判的一次都不调；</li>
 *   <li>返回结果必须过不变量校正：非权限类一律不允许换账号，判断不了就退回 UNKNOWN；</li>
 *   <li>同一句文案判过就缓存，连续失败就熔断 —— 不能让每次未知异常都变成一次等超时。</li>
 * </ol>
 */
public final class RosterArbiter implements RosterGate.Arbiter {

    private static final Logger log = LoggerFactory.getLogger(RosterArbiter.class);

    private static final String SYSTEM_PROMPT = """
            你在给医院 HIS 的排班系统做异常处置。输入是一条排班接口返回的业务异常，\
            以及它发生在什么场景。判断它属于哪一类、该怎么处置。

            只输出 JSON，不要解释、不要代码块：
            {"kind":"PERMISSION|RULE|DUPLICATE|SYSTEM|UNKNOWN","switchAccount":true|false,"giveUpPerson":true|false,"reason":"不超过20字的依据"}

            分类口径：
            - PERMISSION：当前登录岗位没有该科室/该功能的数据范围（无权、越权、不在数据范围内）。换有全院范围的账号可能通过。
            - RULE：排班规则冲突（时间重叠、岗后最短休息接不上、连续夜班超限、同单元已排休息、人不在院）。换谁来写都是同一结果，只能换人、换天或改这条排班。
            - DUPLICATE：已经排过、已存在，按成功处理。
            - SYSTEM：被测系统内部错误、超时，可以退避重试。
            - UNKNOWN：确实判断不了。

            约束：只有 PERMISSION 允许 switchAccount=true；RULE 必须 giveUpPerson=true。
            """;

    private final BizSimProperties.AiArbiter cfg;
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient client;
    /** 归一化文案 → 判定：同一句话不反复问模型。 */
    private final Map<String, RosterGate.Verdict> cache = new LinkedHashMap<>();
    private int failures;
    private long circuitOpenUntil;

    private RosterArbiter(BizSimProperties.AiArbiter cfg) {
        this.cfg = cfg;
        this.client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3))
                .build();
    }

    /** 没配或关掉时返回 null：调用方拿到 null 就退回纯规则表。 */
    public static RosterArbiter of(BizSimProperties props) {
        BizSimProperties.AiArbiter cfg = props == null ? null : props.getAiArbiter();
        if (cfg == null || !cfg.isEnabled() || cfg.getBaseUrl() == null || cfg.getBaseUrl().isBlank()) {
            return null;
        }
        log.info("排班异常处置助手已开启：{}（{}）", cfg.getModel(), cfg.getBaseUrl());
        return new RosterArbiter(cfg);
    }

    @Override
    public RosterGate.Verdict arbitrate(int bizCode, String message, String context) {
        if (System.currentTimeMillis() < circuitOpenUntil) {
            return null;
        }
        String key = normalize(message);
        synchronized (cache) {
            RosterGate.Verdict hit = cache.get(key);
            if (hit != null) {
                return hit;
            }
        }
        RosterGate.Verdict verdict = ask(bizCode, message, context);
        if (verdict == null) {
            failures++;
            if (failures >= cfg.getFailureThreshold()) {
                circuitOpenUntil = System.currentTimeMillis() + cfg.getCircuitSeconds() * 1000L;
                failures = 0;
                log.warn("排班异常处置助手连续失败，熔断 {} 秒内不再调用模型", cfg.getCircuitSeconds());
            }
            return null;
        }
        failures = 0;
        synchronized (cache) {
            if (cache.size() > 500) {
                cache.clear();
            }
            cache.put(key, verdict);
        }
        return verdict;
    }

    private RosterGate.Verdict ask(int bizCode, String message, String context) {
        try {
            ObjectNode body = mapper.createObjectNode();
            body.put("model", cfg.getModel());
            body.put("temperature", 0);
            body.put("max_tokens", 120);
            body.put("stream", false);
            ArrayNode messages = body.putArray("messages");
            messages.addObject().put("role", "system").put("content", SYSTEM_PROMPT);
            messages.addObject().put("role", "user").put("content",
                    "错误码：" + bizCode + "\n场景：" + (context == null ? "" : context)
                            + "\n文案：" + message);

            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(cfg.getBaseUrl()))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofMillis(Math.max(1000, cfg.getTimeoutMs())))
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8));
            if (cfg.getApiKey() != null && !cfg.getApiKey().isBlank()) {
                b.header("Authorization", "Bearer " + cfg.getApiKey());
            }
            HttpResponse<String> resp = client.send(b.build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() / 100 != 2) {
                log.debug("排班异常处置助手返回 HTTP {}：{}", resp.statusCode(),
                        resp.body().substring(0, Math.min(200, resp.body().length())));
                return null;
            }
            JsonNode content = mapper.readTree(resp.body())
                    .path("choices").path(0).path("message").path("content");
            return parse(content.asText(""), message);
        } catch (Exception e) {
            log.debug("排班异常处置助手调用失败：{}", e.getMessage());
            return null;
        }
    }

    /** 解析模型的 JSON；包了 ```json 围栏、夹了说明文字都能捞出来，捞不到就当判断不了。 */
    RosterGate.Verdict parse(String content, String rawMessage) {
        if (content == null || content.isBlank()) {
            return null;
        }
        int from = content.indexOf('{');
        int to = content.lastIndexOf('}');
        if (from < 0 || to <= from) {
            return null;
        }
        try {
            JsonNode n = mapper.readTree(content.substring(from, to + 1));
            String kind = n.path("kind").asText("").trim().toUpperCase();
            RosterGate.Kind k;
            try {
                k = RosterGate.Kind.valueOf(kind);
            } catch (Exception e) {
                return null;
            }
            if (k == RosterGate.Kind.UNKNOWN) {
                return null;
            }
            // 不变量：只有权限类才谈得上换账号，且权限类不算「这个人不行」（换账号能救）；
            // 规则类必须放弃这个人的这一天，避免拿同一个撞班的人反复重试
            boolean switchAccount = k == RosterGate.Kind.PERMISSION && n.path("switchAccount").asBoolean(false);
            boolean giveUp = k != RosterGate.Kind.PERMISSION
                    && (k == RosterGate.Kind.RULE || n.path("giveUpPerson").asBoolean(false));
            String advice = n.path("reason").asText("");
            if (advice.isBlank()) {
                advice = switchAccount ? "模型判定：换有全院数据范围的岗位重写"
                        : k == RosterGate.Kind.RULE ? "模型判定：规则冲突，换人/换天"
                        : "模型判定：" + k;
            }
            log.info("排班异常由模型判定为 {}（{}）→ {}", k, trim(rawMessage), advice);
            return new RosterGate.Verdict(k, switchAccount, giveUp, advice);
        } catch (Exception e) {
            return null;
        }
    }

    /** 归一化：数字（日期、ID、小时数）抹成占位符，同一类文案命中同一条缓存。 */
    private static String normalize(String message) {
        return message == null ? "" : message.replaceAll("[0-9]+([.:][0-9]+)?", "#").trim();
    }

    private static String trim(String text) {
        if (text == null) {
            return "";
        }
        return text.length() <= 80 ? text : text.substring(0, 80) + "…";
    }
}