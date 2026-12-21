package com.cs.simlab.common.http;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 同一类失败在一段时间内只喊一次。
 *
 * <p>巡检是死循环，HIS 一停，每个 tick 都会以同一条理由失败。日志被同一行刷满等于没有日志：
 * 真正的异常（某一张单子的业务错）反而淹在里面。这里按 key 做时间窗去重：
 * 窗口内第一次允许 WARN，后续调用方落 DEBUG，既不丢"还在挂"的事实，也不再刷屏。
 *
 * <p>放在 common/http 是因为它服务的正是"调 HIS 失败"这一类；纯内存，不落库。
 */
public final class FailureLog {

    private static final Map<String, Long> LAST_AT = new ConcurrentHashMap<>();

    private FailureLog() {
    }

    /**
     * 这次失败该不该喊出来。
     *
     * @param key     失败种类（同一 key 共享一个时间窗，例如 {@code "journey:建档"}）
     * @param seconds 窗口长度：窗口内只允许返回 true 一次
     * @return true = 第一次（调用方打 WARN）；false = 窗口内已经喊过（调用方打 DEBUG）
     */
    public static boolean allow(String key, long seconds) {
        if (key == null || seconds <= 0) {
            return true;
        }
        long now = System.currentTimeMillis();
        boolean[] first = {false};
        LAST_AT.compute(key, (k, last) -> {
            if (last == null || now - last >= seconds * 1000L) {
                first[0] = true;
                return now;
            }
            return last;
        });
        return first[0];
    }

    /** 这一次成功了：把同 key 的窗口清掉，下一次失败仍然能立刻看到。 */
    public static void clear(String key) {
        if (key != null) {
            LAST_AT.remove(key);
        }
    }
}
