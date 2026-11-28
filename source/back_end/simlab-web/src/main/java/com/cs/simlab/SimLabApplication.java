package com.cs.simlab;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 唯一的可执行进程。
 *
 * <p>放在 com.cs.simlab 根包下：device / biz / web / common 都是它的子包，
 * 组件扫描走默认范围，注解不需要带任何包名。
 *
 * <p>设备侧与业务侧的装配在 {@link com.cs.simlab.web.SimLabConfig}，这里只负责启动。
 */
@SpringBootApplication
@EnableScheduling
public class SimLabApplication {

    public static void main(String[] args) {
        SpringApplication.run(SimLabApplication.class, args);
    }
}
