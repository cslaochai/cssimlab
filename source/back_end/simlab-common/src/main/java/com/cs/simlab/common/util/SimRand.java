package com.cs.simlab.common.util;

import java.util.Random;

/**
 * 仿真统一随机源：整个仿真进程共用一个按 {@code cs-sim.seed} 播种的 Random，
 * 替代散落在各服务里的 {@code ThreadLocalRandom.current()} / {@code new Random()} / {@code Math.random()}。
 *
 * <p>seed 填正数：同一套配置重启后抽样序列一致，同一场演示可复现；seed 填 0：取启动纳秒，每次不同。
 * 由 {@code BizSimProperties} 在配置绑定完成后调用 {@link #configure(long)} 初始化。
 */
public final class SimRand {

    private static volatile Random shared = new Random(20260101L);

    private SimRand() {
    }

    /** 启动时按配置重置种子；0 表示每次启动都不同。 */
    public static void configure(long configured) {
        shared = new Random(configured == 0 ? System.nanoTime() : configured);
    }

    /** 线程安全的共享实例：支持 nextInt / nextLong / nextDouble / nextBoolean 等。 */
    public static Random r() {
        return shared;
    }
}