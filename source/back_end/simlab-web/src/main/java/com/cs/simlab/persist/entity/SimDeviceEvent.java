package com.cs.simlab.persist.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 设备事件流水（sim_device_event）：告警、状态变更、操作事件的历史留痕。
 *
 * <p>挂得到业务实例的 {@code instanceId} 写上，挂不到实例的纯设备告警留空；
 * 高频遥测曲线仍走 TDengine，本表只存离散事件。
 */
@Data
@TableName("sim_device_event")
public class SimDeviceEvent {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    private String deviceId;
    private String deviceType;

    /** 关联业务实例；挂不到实例为空。 */
    private Long instanceId;

    /** 关联业务单号（机器人配送单等）。 */
    private String refNo;

    private String eventCode;

    /** 级别：1 提示 / 2 警告 / 3 危急。 */
    private Integer eventLevel;

    private String detail;

    /** 事件附加维度 JSON。 */
    private String extraJson;

    private LocalDateTime eventTime;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
}
