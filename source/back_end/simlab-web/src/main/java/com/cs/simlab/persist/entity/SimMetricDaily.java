package com.cs.simlab.persist.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 指标日聚合（sim_metric_daily）：按天 × 链路 × 指标键累计，重启后可恢复历史口径。
 */
@Data
@TableName("sim_metric_daily")
public class SimMetricDaily {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    private LocalDate statDate;
    private String bizType;
    private String metricKey;
    private Long metricValue;
    private String extraJson;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;
}
