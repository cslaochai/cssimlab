package com.cs.simlab.persist.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 设备当前态快照（sim_device_snapshot），按设备号 UPSERT。
 *
 * <p>只存当前态与变更点；高频遥测曲线仍走 MQTT → HIS IoT / TDengine，不在此重复落库。
 */
@Data
@TableName("sim_device_snapshot")
public class SimDeviceSnapshot {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    private String deviceId;
    private String deviceType;
    private String state;
    private String powerType;
    private Integer battery;

    /** 关键指标快照 JSON（血压/心率/扫描进度/管电压…） */
    private String metricsJson;

    private LocalDateTime lastReport;
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;
}
