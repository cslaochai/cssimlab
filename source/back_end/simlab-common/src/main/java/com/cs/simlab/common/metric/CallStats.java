package com.cs.simlab.common.metric;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * 单个步骤的调用统计：成功 / 业务码失败 / HTTP 失败 分开计，
 * 并把最近 4096 次耗时留在环形数组里算分位。
 *
 * <p>业务码失败单独计是对的：造数场景里「号源已抢完」这类预期拒绝和「500」必须能一眼分开，
 * 否则报告全是红点却看不出是业务约束还是系统炸了。
 */
public final class CallStats {

    private static final int CAPACITY = 4096;

    private final LongAdder attempts = new LongAdder();
    private final LongAdder okCount = new LongAdder();
    private final LongAdder expectedCount = new LongAdder();
    private final LongAdder bizErrCount = new LongAdder();
    private final LongAdder httpErrCount = new LongAdder();
    private final ConcurrentHashMap<String, LongAdder> bizCodes = new ConcurrentHashMap<>();

    private final long[] latency = new long[CAPACITY];
    private int cursor;

    public void recordOk(long ms) {
        attempts.increment();
        okCount.increment();
        sample(ms);
    }

    /** 命中 allowCodes 的拒绝（号源耗尽等）：不是故障，但也不能算成功。 */
    public void recordExpected(String code, long ms) {
        attempts.increment();
        expectedCount.increment();
        bump(code);
        sample(ms);
    }

    public void recordBiz(String code, long ms) {
        attempts.increment();
        bizErrCount.increment();
        bump(code);
        sample(ms);
    }

    public void recordHttp(long ms) {
        attempts.increment();
        httpErrCount.increment();
        sample(ms);
    }

    /**
     * 业务断言不通过（例如账单已收 ≠ 应缴）。
     * 单独一个 code 计数，否则它会混在 HTTP 成功里，账目错了但看板一片绿。
     */
    public void recordAssert() {
        attempts.increment();
        bizErrCount.increment();
        bump("ASSERT");
    }

    public long attempts() {
        return attempts.sum();
    }

    public long okCount() {
        return okCount.sum();
    }

    public long bizErrCount() {
        return bizErrCount.sum();
    }

    public long httpErrCount() {
        return httpErrCount.sum();
    }

    private void bump(String code) {
        bizCodes.computeIfAbsent(code == null ? "null" : code, k -> new LongAdder()).increment();
    }

    private synchronized void sample(long ms) {
        latency[cursor] = ms;
        cursor = (cursor + 1) % CAPACITY;
    }

    private synchronized long[] samples() {
        int filled = (int) Math.min(attempts.sum(), CAPACITY);
        long[] out = Arrays.copyOf(latency, filled);
        Arrays.sort(out);
        return out;
    }

    public Map<String, Object> snapshot() {
        long[] sorted = samples();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("attempts", attempts.sum());
        m.put("ok", okCount.sum());
        m.put("expected", expectedCount.sum());
        m.put("bizError", bizErrCount.sum());
        m.put("httpError", httpErrCount.sum());
        m.put("p50", percentile(sorted, 50));
        m.put("p95", percentile(sorted, 95));
        m.put("p99", percentile(sorted, 99));

        List<Map.Entry<String, LongAdder>> codes = new ArrayList<>(bizCodes.entrySet());
        codes.sort(Comparator.comparingLong(e -> -e.getValue().sum()));
        Map<String, Object> codeMap = new LinkedHashMap<>();
        for (Map.Entry<String, LongAdder> e : codes) {
            codeMap.put(e.getKey(), e.getValue().sum());
        }
        m.put("codes", codeMap);
        return m;
    }

    private static long percentile(long[] sorted, int p) {
        if (sorted.length == 0) {
            return 0;
        }
        int idx = (int) Math.ceil(p / 100.0 * sorted.length) - 1;
        return sorted[Math.max(0, Math.min(sorted.length - 1, idx))];
    }
}
