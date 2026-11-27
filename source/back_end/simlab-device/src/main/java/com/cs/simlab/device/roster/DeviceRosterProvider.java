package com.cs.simlab.device.roster;

import java.util.List;

/**
 * 设备清单来源。
 *
 * <p>仿真运行时按 HIS 台账真实清单建池，而不是在模拟器里自造编号、名称、区域。
 * 取不到清单（HIS 不可达、未配置实现）时返回空列表，引擎退回本地默认规模兜底。
 */
public interface DeviceRosterProvider {

    /**
     * 拉取当前启用的设备档案清单。
     *
     * @return 设备档案；取不到时抛异常或返回空列表，由调用方兜底
     */
    List<DeviceRosterEntry> loadRoster() throws Exception;
}
