package com.cs.simlab.web;

import com.cs.simlab.biz.config.BizSimProperties;
import com.cs.simlab.biz.hisread.HisReadPort;
import com.cs.simlab.biz.engine.BizSimulationEngine;
import com.cs.simlab.common.scenario.Scenario;
import com.cs.simlab.common.scenario.ScenarioLoader;
import com.cs.simlab.device.config.DevicePlatformProperties;
import com.cs.simlab.device.device.BedOccupancyProvider;
import com.cs.simlab.device.engine.DevicePlatformEngine;
import com.cs.simlab.device.roster.DeviceRosterProvider;
import com.cs.simlab.persist.SimPersistService;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

/**
 * 启动壳的装配：配置类登记 + 业务引擎的构造。
 *
 * <p>两个 {@code @ConfigurationProperties} 类显式登记在这里，启动类就不用写
 * {@code @ConfigurationPropertiesScan} 那种按包扫的注解。
 *
 * <p>剧本是数据不是 Bean：启动时从 jar 内 scenarios/ 或外部目录加载一次。
 */
@Configuration
@EnableConfigurationProperties({BizSimProperties.class, DevicePlatformProperties.class})
public class SimLabConfig {

    /** 设备台账只读来源：模拟器按 HIS 真实档案建池，不自行造编号/名称/区域。 */
    @Bean
    public DeviceRosterProvider deviceRosterProvider(BizSimProperties props) {
        return new HisRestDeviceRosterProvider(props);
    }

    /**
     * 床垫/监护仪的 ADT 门禁：按 HIS 在院名单判断"这张床现在有没有人"。
     * 空床设备只在线待机，不产生患者体征——设备在跑不等于床上有人。
     */
    @Bean
    public BedOccupancyProvider bedOccupancyProvider(BizSimProperties props) {
        return new HisRestBedOccupancyProvider(props);
    }

    /** 门诊全链路仿真：跨岗位的一条龙，和剧本引擎共用同一个 HIS 地址。 */
    @Bean
    public JourneyService journeyService(BizSimProperties props, DevicePlatformEngine devices,
                                         SimPersistService persist, HisReadPort hisRead) {
        JourneyService service = new JourneyService(props, devices);
        service.setPersist(persist);
        // 目录类基础数据（药品、检验/检查项目）直读 HIS 库，不再走 selectList 接口
        service.setHisRead(hisRead);
        return service;
    }

    @Bean
    public BizSimulationEngine bizSimulationEngine(BizSimProperties props) throws IOException {
        Path dir = props.getScenarioDir() == null || props.getScenarioDir().isBlank()
                ? null
                : Paths.get(props.getScenarioDir());
        List<Scenario> scenarios = ScenarioLoader.load(dir, "classpath*:scenarios/*.yaml");
        return new BizSimulationEngine(props, scenarios);
    }
}
