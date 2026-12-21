package com.cs.simlab.common.http;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 进程内失败账本：同一条单子/同一个术式失败后，先关它一段时间再来。
 *
 * <p>为什么需要它：仿真巡检是死循环，每 10 秒/每 3 分钟一轮。HIS 明确拒绝的事（PIN 错、适应证不符、
 * 数据范围外）原样重发永远同一结果，日志会被刷成一片 WARN，真正的异常反而看不见。
 * 这里按 {@link FailurePolicy} 的分类给冷却，并在第一次失败时让调用方打 WARN，之后静默。
 *
 * <p>只放内存：进程重启就清空，正好配合「重启一次重新试一遍」的调试习惯。
 */
public final class FailureGuard {

    private static final class Entry {
        final FailureKind kind;
        final long untilMs;
        final String message;
        long hits;
        final long firstAtMs;

        Entry(FailureKind kind, long untilMs, String message) {
            this.kind = kind;
            this.untilMs = untilMs;
            this.message = message == null ? "" : message;
            this.hits = 1;
            this.firstAtMs = System.currentTimeMillis();
        }
    }

    private final Map<String, Entry> entries = new ConcurrentHashMap<>();
    private final String scope;

    public FailureGuard(String scope) {
        this.scope = scope == null ? "" : scope;
    }

    /** 这个键是否还在冷却里。 */
    public boolean blocked(String key) {
        Entry e = entries.get(key);
        if (e == null) {
            return false;
        }
        long now = System.currentTimeMillis();
        if (now >= e.untilMs) {
            entries.remove(key, e);
            return false;
        }
        return true;
    }

    /** 还剩多少秒解冻（不在冷却里返回 0）。 */
    public long remainingSeconds(String key) {
        Entry e = entries.get(key);
        if (e == null) {
            return 0L;
        }
        return Math.max(0L, (e.untilMs - System.currentTimeMillis()) / 1000L);
    }

    /**
     * 记一次失败。
     *
     * @return true = 这个键第一次失败（调用方该打 WARN）；false = 已在冷却中（打 DEBUG 即可）
     */
    public boolean record(String key, FailureKind kind, String message) {
        if (key == null || kind == null || FailurePolicy.cooldownSeconds(kind) <= 0) {
            return false;
        }
        long until = System.currentTimeMillis() + FailurePolicy.cooldownSeconds(kind) * 1000L;
        Entry prev = entries.get(key);
        if (prev != null && prev.kind == kind && until < prev.untilMs) {
            // 已经在更长的冷却里：不要因为又撞了一次而缩短它
            prev.hits++;
            return false;
        }
        entries.put(key, new Entry(kind, until, message));
        return prev == null;
    }

    /** 一次失败用 CallResult 直接登记；DUPLICATE/OK 会自动跳过。 */
    public boolean record(String key, CallResult r) {
        return record(key, FailurePolicy.classify(r), r == null ? "" : r.message());
    }

    /** 动作成功了就把这条失败记录清掉，别让旧的冷却挡住恢复后的链路。 */
    public void clear(String key) {
        if (key != null) {
            entries.remove(key);
        }
    }

    public int size() {
        return entries.size();
    }

    /** 看板用：当前还在冷却里的键与剩余秒数（按剩余时间倒序，最多 limit 条）。 */
    public Map<String, Object> snapshot(int limit) {
        long now = System.currentTimeMillis();
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map.Entry<String, Entry> e : entries.entrySet()) {
            Entry v = e.getValue();
            if (v.untilMs <= now) {
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", e.getKey());
            m.put("kind", v.kind.name());
            m.put("kindText", FailurePolicy.describe(v.kind));
            m.put("remainingSeconds", (v.untilMs - now) / 1000L);
            m.put("hits", v.hits);
            m.put("message", v.message);
            rows.add(m);
        }
        rows.sort(Comparator.comparingLong((Map<String, Object> m) -> (Long) m.get("remainingSeconds")).reversed());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scope", scope);
        out.put("total", rows.size());
        out.put("items", rows.size() > limit ? rows.subList(0, Math.max(0, limit)) : rows);
        return out;
    }
}
