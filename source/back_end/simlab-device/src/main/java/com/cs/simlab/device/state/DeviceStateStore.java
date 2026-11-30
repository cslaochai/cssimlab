package com.cs.simlab.device.state;

import java.util.Map;

/**
 * 设备续跑检查点的读取入口。
 *
 * <p>设备层只负责"导出/恢复自己的运行时状态"，具体存哪儿（MySQL 留痕库、Redis、文件）
 * 由上层实现——设备模块因此不依赖任何持久化框架。
 */
public interface DeviceStateStore {

    /**
     * 取某台设备最近一次可信的检查点；没有记录、或记录太旧（超过阈值）返回 null。
     * 太旧的检查点不复用：设备停了两小时的"配送中"续跑没有意义，按初始态上线更干净。
     */
    Map<String, Object> loadCheckpoint(String deviceId);
}

