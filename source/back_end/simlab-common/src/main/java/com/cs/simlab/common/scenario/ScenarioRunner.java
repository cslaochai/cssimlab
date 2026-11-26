package com.cs.simlab.common.scenario;

import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.cs.simlab.common.metric.CallStats;
import com.cs.simlab.common.metric.MetricsRegistry;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

/**
 * 场景执行器：按步骤顺序调用，失败即停。
 *
 * <p>失败即停不是偷懒：后面的步骤依赖前面的产物（没挂上号就查不到待结算），
 * 继续跑只会把「前序失败」放大成一串 500，把真正的第一现场埋掉。
 */
public final class ScenarioRunner {

    public record Outcome(boolean success, String scenarioId, String failedStep, int code, String message) {
    }

    private final JsonHttp http;
    private final MetricsRegistry metrics;

    public ScenarioRunner(JsonHttp http, MetricsRegistry metrics) {
        this.http = http;
        this.metrics = metrics;
    }

    public Outcome run(Scenario scenario, VarContext ctx, String token) {
        for (Step step : scenario.steps()) {
            if (!step.requires().isEmpty() && step.requires().stream().anyMatch(v -> !ctx.has(v))) {
                continue;
            }

            String path = ctx.resolve(step.path());
            String body = ctx.resolve(step.body());
            CallResult result = "GET".equals(step.method())
                    ? http.get(path, token)
                    : http.post(path, token, body);

            CallStats stats = metrics.step(scenario.id() + ":" + step.id());
            String key = String.valueOf(result.bizCode());

            if (!result.transportOk()) {
                stats.recordHttp(result.elapsedMs());
                return new Outcome(false, scenario.id(), step.id(), result.httpStatus(), result.message());
            }
            if (result.bizCode() != 200) {
                if (step.allowCodes().contains(result.bizCode())) {
                    stats.recordExpected(key, result.elapsedMs());
                } else {
                    stats.recordBiz(key, result.elapsedMs());
                    return new Outcome(false, scenario.id(), step.id(), result.bizCode(), result.message());
                }
            } else {
                stats.recordOk(result.elapsedMs());
            }

            for (Map.Entry<String, String> e : step.save().entrySet()) {
                List<JsonNode> values = JsonPathLite.find(result.data(), e.getValue());
                if (values.isEmpty()) {
                    continue;
                }
                if (values.size() > 1) {
                    // [*] 造型的批量结果：保留 JSON 数组原文，可直接拼回下一个请求体
                    ctx.put(e.getKey(), "[" + String.join(",", values.stream().map(JsonNode::toString).toList()) + "]");
                } else {
                    String v = JsonPathLite.toVar(values.get(0));
                    if (v != null) {
                        ctx.put(e.getKey(), v);
                    }
                }
            }

            if (step.check() != null && !checkPassed(step.check(), ctx)) {
                stats.recordAssert();
                return new Outcome(false, scenario.id(), step.id(), 599,
                        "业务断言不通过：" + ctx.resolve(step.check()));
            }

            VarContext.think(scenario.thinkMs());
        }
        return new Outcome(true, scenario.id(), null, 200, "ok");
    }

    /**
     * 断言只支持一种形态：{@code "${a} == ${b}"}。
     * 两侧都能解析成数字就按数值比（1 vs 1.00 算相等），否则按字符串比。
     * 不引入表达式引擎：断言写复杂了，出错时运维只会把它注释掉，等于没有。
     */
    private boolean checkPassed(String check, VarContext ctx) {
        String resolved = ctx.resolve(check);
        String[] parts = resolved.split("==");
        if (parts.length != 2) {
            return false;
        }
        String left = parts[0].trim();
        String right = parts[1].trim();
        try {
            return new java.math.BigDecimal(left).compareTo(new java.math.BigDecimal(right)) == 0;
        } catch (NumberFormatException ignored) {
            return left.equals(right);
        }
    }
}
