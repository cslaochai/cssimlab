package com.cs.simlab.persist.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 仿真链路实例（sim_run_instance）。
 *
 * <p>一条门诊就诊、一次输液、一单机器人配送都是一个实例；环节明细见 {@link SimRunStep}。
 * 状态：RUNNING 在途 / SUCCESS 成功 / ABORTED 中断 / CANCELLED 取消 / INTERRUPTED 重启遗留。
 */
@Data
@TableName("sim_run_instance")
public class SimRunInstance {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    /** 实例号（SIM+链路类型+yyyyMMdd+序列） */
    private String runNo;

    /** 链路类型：OUTPATIENT/INFUSION/ROBOT/INPATIENT/EMERGENCY/OPERATION */
    private String bizType;

    /** 实例标题（患者/货物/单号快照） */
    private String title;

    private Long patientId;
    private String patientName;
    private Long deptId;
    private String deptName;
    private String doctorName;

    /** 关联 HIS 单号（挂号/输液单/配送单等） */
    private String refNo;

    /** RUNNING/SUCCESS/ABORTED/CANCELLED/INTERRUPTED */
    private String status;

    /** 当前/最后环节 */
    private String stage;

    /** 下一步待办：待换水/待巡视/待拔针/待缴费等 */
    private String nextAction;

    /** 业务幂等键：同一业务单唯一；在途复用，住院补纳可重开终态行 */
    private String idempotencyKey;

    /** 全程用时(秒) */
    private Integer totalSec;

    /** 中断/失败原因 */
    private String failReason;

    /** 关联 HIS 主键与上下文快照 JSON */
    private String detailJson;

    private LocalDateTime startTime;
    private LocalDateTime endTime;
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;
}
