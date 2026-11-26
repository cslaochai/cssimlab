package com.cs.simlab.common.metric;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * 全局指标：按「场景:步骤」聚合，另外维护总请求数与累计 TPS。
 *
 * <p>TPS 用累计值 / 运行时长，不做滑动窗口：造数要看的是「这一轮平均打到多少」，
 * 滑动窗口的瞬时曲线反而会让人误判成抖动。
 */
public final class MetricsRegistry {

    private final Instant startedAt = Instant.now();
    private final ConcurrentHashMap<String, CallStats> steps = new ConcurrentHashMap<>();

    public CallStats step(String key) {
        return steps.computeIfAbsent(key, k -> new CallStats());
    }

    public void reset() {
        steps.clear();
    }

    public Map<String, Object> snapshot() {
        long total = 0;
        long ok = 0;
        long biz = 0;
        long http = 0;
        List<Map<String, Object>> rows = new ArrayList<>();

        for (Map.Entry<String, CallStats> e : steps.entrySet()) {
            CallStats s = e.getValue();
            total += s.attempts();
            ok += s.okCount();
            biz += s.bizErrCount();
            http += s.httpErrCount();
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("key", e.getKey());
            row.putAll(s.snapshot());
            rows.add(row);
        }
        rows.sort(Comparator.comparing(r -> String.valueOf(r.get("key"))));

        long uptime = Math.max(0, Duration.between(startedAt, Instant.now()).getSeconds());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("uptimeSec", uptime);
        m.put("total", total);
        m.put("ok", ok);
        m.put("bizError", biz);
        m.put("httpError", http);
        m.put("tps", uptime == 0 ? 0.0 : Math.round(total * 10.0 / uptime) / 10.0);
        m.put("steps", rows);
        return m;
    }
}
