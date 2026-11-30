package com.cs.simlab.persist.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 设备状态抽样曲线（sim_device_state_log）：每分钟一条，保留 30 天。
 *
 * <p>当前态在 sim_device_snapshot（10 秒 UPSERT），本表只做"回看"：某台机器人昨天几点在等梯、
 * 某台泵夜里液量掉了多少。高频遥测曲线仍在 TDengine，两边不重复。
 */
@Data
@TableName("sim_device_state_log")
public class SimDeviceStateLog {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    private String deviceId;
    private String deviceType;

    /** 科室冗余存一份：按时段按科室聚合时不再回查 profile */
    private String deptName;

    private String state;
    private String phase;
    private Integer battery;
    private String metricsJson;
    private LocalDateTime logTime;
}

