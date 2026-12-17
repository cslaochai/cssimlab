package com.cs.simlab.web;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 统一节拍器：所有「按时间推进」的常驻巡检都登记到这里，不再各自 new 调度线程。
 *
 * <p>两种任务形态：
 * <ul>
 *   <li>固定周期 {@link #registerFixed}：每隔 N 秒巡一轮，异常只记账不杀任务；</li>
 *   <li>自适应 {@link #registerAdaptive}：每轮自己返回下一轮等多少秒，&lt;=0 表示收工
 *       （比如等岗位池就绪时 20 秒追问一次，就绪后回到 3 分钟一轮）。</li>
 * </ul>
 *
 * <p>统一之后才有全局视角：哪些任务在跑、上一轮几点跑的、跑了多久、最近一次报错是什么；
 * 需要排查时可以整体暂停/恢复，或单独立刻触发某一轮（只开后端接口，看板不放按钮）。
 */
@Component
public class SimTickScheduler {

    private static final Logger log = LoggerFactory.getLogger(SimTickScheduler.class);
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final AtomicInteger SEQ = new AtomicInteger();

    /** 自适应任务的一轮：执行并返回距下一轮的秒数；<=0 表示任务结束。 */
    @FunctionalInterface
    public interface Tick {
        long run() throws Exception;
    }

    private static final class Task {
        final String name;
        final long intervalSec;
        final boolean adaptive;
        final Tick body;
        volatile boolean active = true;
        volatile boolean paused;
        volatile long runCount;
        volatile long errorCount;
        volatile long lastAtMs;
        volatile long lastDurationMs;
        volatile String lastError;
        volatile long nextAtMs;
        ScheduledFuture<?> future;

        Task(String name, long intervalSec, boolean adaptive, Tick body) {
            this.name = name;
            this.intervalSec = intervalSec;
            this.adaptive = adaptive;
            this.body = body;
        }
    }

    private final ScheduledThreadPoolExecutor pool;
    private final Map<String, Task> tasks = new ConcurrentHashMap<>();
    private volatile boolean paused = false;

    public SimTickScheduler() {
        // 多个线程：偶尔有一个巡检在等 HIS 接口，不至于把其它节拍全堵住
        pool = new ScheduledThreadPoolExecutor(6, r -> {
            Thread t = new Thread(r, "sim-tick-" + SEQ.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        pool.setRemoveOnCancelPolicy(true);
        pool.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
    }

    /** 注册固定周期任务。同名重复注册会替换旧任务。 */
    public void registerFixed(String name, long initialDelaySec, long intervalSec, Runnable action) {
        long safe = Math.max(1, intervalSec);
        register(name, initialDelaySec, safe, () -> {
            action.run();
            return safe;
        }, false);
    }

    /** 注册自适应任务：每轮返回距下一轮的秒数，<=0 收工。fallbackSec 是抛异常后隔多久重试。 */
    public void registerAdaptive(String name, long initialDelaySec, long fallbackSec, Tick tick) {
        register(name, initialDelaySec, Math.max(1, fallbackSec), tick, true);
    }

    private synchronized void register(String name, long initialDelaySec, long intervalSec, Tick body, boolean adaptive) {
        Task old = tasks.remove(name);
        if (old != null) {
            old.active = false;
            if (old.future != null) {
                old.future.cancel(false);
            }
        }
        Task t = new Task(name, intervalSec, adaptive, body);
        tasks.put(name, t);
        schedule(t, Math.max(0, initialDelaySec));
    }

    private void runTask(Task t) {
        if (!t.active) {
            return;
        }
        if (paused || t.paused) {
            // 暂停期间只做低成本探活，恢复后一秒内接着跑
            schedule(t, 1);
            return;
        }
        long start = System.currentTimeMillis();
        long next;
        try {
            next = t.body.run();
            t.lastError = null;
        } catch (Throwable e) {
            t.errorCount++;
            t.lastError = e.getClass().getSimpleName() + ": " + e.getMessage();
            log.debug("节拍任务 {} 异常：{}", t.name, t.lastError);
            // 异常不杀任务：自适应任务按兜底间隔重试，固定周期任务照常等下一轮
            next = t.intervalSec;
        }
        t.runCount++;
        t.lastAtMs = start;
        t.lastDurationMs = System.currentTimeMillis() - start;
        if (next <= 0) {
            t.active = false;
            t.nextAtMs = 0;
            log.info("节拍任务 {} 已结束", t.name);
            return;
        }
        schedule(t, next);
    }

    private void schedule(Task t, long delaySec) {
        if (!t.active) {
            return;
        }
        long d = Math.max(0, delaySec);
        t.nextAtMs = System.currentTimeMillis() + d * 1000L;
        try {
            t.future = pool.schedule(() -> runTask(t), d, TimeUnit.SECONDS);
        } catch (RejectedExecutionException ignored) {
            // 进程退出阶段池子已关，忽略
        }
    }

    // ------------------------------------------------------------------
    // 控制面（仅后端接口调用，观察台不放按钮）
    // ------------------------------------------------------------------

    public boolean isPaused() {
        return paused;
    }

    public void pauseAll() {
        paused = true;
        log.info("统一节拍器已暂停：{} 个任务停止推进", tasks.size());
    }

    public void resumeAll() {
        paused = false;
        log.info("统一节拍器已恢复：{} 个任务继续推进", tasks.size());
    }

    public boolean pause(String name) {
        Task t = tasks.get(name);
        if (t == null) {
            return false;
        }
        t.paused = true;
        return true;
    }

    public boolean resume(String name) {
        Task t = tasks.get(name);
        if (t == null) {
            return false;
        }
        t.paused = false;
        return true;
    }

    /** 立刻跑一轮（不改原有节拍的下次执行点）。 */
    public synchronized boolean triggerNow(String name) {
        Task t = tasks.get(name);
        if (t == null || !t.active) {
            return false;
        }
        if (t.future != null) {
            t.future.cancel(false);
        }
        schedule(t, 0);
        return true;
    }

    /** 取消并移除任务（手动停止某条流量发生器等）。 */
    public synchronized boolean cancel(String name) {
        Task t = tasks.remove(name);
        if (t == null) {
            return false;
        }
        t.active = false;
        if (t.future != null) {
            t.future.cancel(false);
        }
        return true;
    }

    /** 当前所有登记任务的状态快照，给排查接口用。 */
    public List<Map<String, Object>> status() {
        List<Map<String, Object>> out = new ArrayList<>();
        tasks.values().stream().sorted(Comparator.comparing(t -> t.name)).forEach(t -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", t.name);
            m.put("kind", t.adaptive ? "adaptive" : "fixed");
            m.put("intervalSec", t.adaptive ? null : t.intervalSec);
            m.put("active", t.active);
            m.put("paused", t.paused);
            m.put("runCount", t.runCount);
            m.put("errorCount", t.errorCount);
            m.put("lastRunAt", t.lastAtMs > 0
                    ? LocalDateTime.now().minusSeconds(Math.max(0, (System.currentTimeMillis() - t.lastAtMs) / 1000))
                            .format(TS)
                    : null);
            m.put("lastDurationMs", t.lastAtMs > 0 ? t.lastDurationMs : null);
            m.put("nextInSec", t.active && t.nextAtMs > 0
                    ? Math.max(0, (t.nextAtMs - System.currentTimeMillis()) / 1000)
                    : null);
            m.put("lastError", t.lastError);
            out.add(m);
        });
        return out;
    }

    @PreDestroy
    public void shutdown() {
        tasks.values().forEach(t -> t.active = false);
        pool.shutdownNow();
    }
}