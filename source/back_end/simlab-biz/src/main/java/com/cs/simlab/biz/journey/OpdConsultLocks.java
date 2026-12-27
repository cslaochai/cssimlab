package com.cs.simlab.biz.journey;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 门诊医生接诊锁注册表：同一医生「叫号 → 问诊 → 结诊」整段串行，正常接诊循环与超时接管共用。
 *
 * <p>正常链路用阻塞式 {@link #lock(long)} 排队（患者在候诊区等）；超时接管线程用
 * {@link #tryLock(long)}——锁被活跃接诊循环持有时立刻放弃，绝不抢一个正在正常问诊的医生，
 * 只接管 worker 已中断、锁已释放但队列仍挂在「就诊中」的残留单。
 */
public final class OpdConsultLocks {

    private static final ConcurrentHashMap<String, ReentrantLock> LOCKS = new ConcurrentHashMap<>();

    private OpdConsultLocks() {
    }

    private static ReentrantLock lockOf(long employeeId) {
        return LOCKS.computeIfAbsent(String.valueOf(employeeId), k -> new ReentrantLock());
    }

    /** 正常接诊链路：拿不到锁就排队，直到上一位结诊完成。 */
    public static void lock(long employeeId) {
        lockOf(employeeId).lock();
    }

    /** 只释放当前线程持有的锁，避免误释放超时接管线程/其他线程的锁。 */
    public static void unlock(long employeeId) {
        ReentrantLock l = LOCKS.get(String.valueOf(employeeId));
        if (l != null && l.isHeldByCurrentThread()) {
            l.unlock();
        }
    }

    /** 超时接管：医生正被活跃接诊占用时返回 false，调用方本轮跳过该医生。 */
    public static boolean tryLock(long employeeId) {
        return lockOf(employeeId).tryLock();
    }
}
