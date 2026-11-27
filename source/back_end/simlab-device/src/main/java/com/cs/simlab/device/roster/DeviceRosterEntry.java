package com.cs.simlab.device.roster;

/**
 * HIS 设备台账（biz_iot_device）里的一条设备档案，模拟器按它建运行时。
 *
 * <p>编号/类型/名称/位置/绑定关系以 HIS 为准；采样周期、故障概率、电量衰减等仿真参数
 * 仍走 {@code cs-platform} 配置，不进台账。
 *
 * @param deviceNo     设备编号（MQTT 主题里的设备标识）
 * @param deviceType    设备类型：coldchain/infusion/asset/env/gas/bed/monitor/dialysis/cabinet/uv/robot
 * @param deviceName   设备名称（台账登记名）
 * @param deptName     归属科室名称
 * @param location     安装位置/授权区域
 * @param bedNo        固定安装床位号（床垫/床旁监测类专用，其他类型为空）
 * @param equipmentId  资产标签绑定的设备台账ID（仅 asset 类型，未绑定为空）
 */
public record DeviceRosterEntry(String deviceNo, String deviceType, String deviceName,
                                String deptName, String location, String bedNo, Long equipmentId) {
}
