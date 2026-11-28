package com.cs.simlab.device.event;

import java.util.Map;

/**
 * 设备事件回调（设备模块 → 留痕层）。
 *
 * <p>设备运行时只负责模拟物理过程并通过 MQTT 上报；事件要不要落库、挂到哪个业务实例，
 * 由 Web 层装配的实现决定。设备模块不依赖持久化包，便于脱离数据库单测。
 */
public interface DeviceEventSink {

    /**
     * 设备产生一条离散事件（告警 / 状态变更 / 操作记录）。
     *
     * @param deviceId   设备编号
     * @param deviceType 设备类型
     * @param refNo      关联业务单号（机器人配送单等）；无则为空
     * @param location   位置/床位/座位标签，用于反查在途业务实例；无则为空
     * @param code       事件码
     * @param level      级别：1 提示 / 2 警告 / 3 危急
     * @param detail     事件明细
     * @param extra      附加维度（货物、指标快照等），可空
     */
    void onDeviceEvent(String deviceId, String deviceType, String refNo, String location,
                       String code, int level, String detail, Map<String, Object> extra);
}
