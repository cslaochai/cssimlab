package com.cs.simlab.device.device;

/**
 * 「这个床位现在有没有在院患者」的唯一口径。
 *
 * <p>床垫/床旁监护仪是固定设备，设备在线不等于床上有人。设备造的是"某位患者的体征"，
 * 没有患者就没有可解释的对象——空床只能待机，不能继续出心率/呼吸/血压。
 *
 * <p>返回值三态：
 * <ul>
 *   <li>{@code TRUE}：该病区该床有在院患者，正常采集；</li>
 *   <li>{@code FALSE}：床位空着（未分配/已出院），设备转空床待机，不产生患者体征；</li>
 *   <li>{@code null}：暂时判断不了（HIS 不可达/位置没写病区）。设备保持当前状态，不因一次接口抖动把整层病区打成待机。</li>
 * </ul>
 */
public interface BedOccupancyProvider {

    /**
     * @param location 设备台账里的安装位置（例如「消化内科一病区 09床」），用于识别病区
     * @param bedNo    床位号（例如 09）
     * @return 是否有在院患者；null 表示未知
     */
    Boolean hasPatient(String location, String bedNo);
}
