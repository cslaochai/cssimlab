package com.cs.simlab.common.profile;

/**
 * 一次仿真的运行档位。
 *
 * <p>steady：按日内曲线持续造数，TPS 是「峰值上限」，实际按当前时段打折。
 * burst：固定并发死循环，不睡不等，用来压吞吐上限。
 * loop：固定几个常驻循环，每次之间随机停顿几百毫秒——模拟“人干活”的节奏，
 * 不受 TPS 与曲线约束，一直跑。
 *
 * @param minutes 运行时长，0 表示常驻直到手动 stop
 */
public record SimProfile(String mode, int tps, int concurrency, int minutes) {

    public static final String STEADY = "steady";
    public static final String BURST = "burst";
    public static final String LOOP = "loop";

    public boolean burst() {
        return BURST.equalsIgnoreCase(mode);
    }

    public boolean loop() {
        return LOOP.equalsIgnoreCase(mode);
    }

    public SimProfile validate() {
        if (!STEADY.equalsIgnoreCase(mode) && !BURST.equalsIgnoreCase(mode) && !LOOP.equalsIgnoreCase(mode)) {
            throw new IllegalArgumentException("mode 只能是 steady、loop 或 burst");
        }
        return new SimProfile(mode.toLowerCase(), Math.max(1, tps), Math.max(1, concurrency), Math.max(0, minutes));
    }
}
