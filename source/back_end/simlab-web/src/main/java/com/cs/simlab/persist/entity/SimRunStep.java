package com.cs.simlab.persist.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 仿真链路环节事件（sim_run_step）：实例下每一步的岗位、接口、耗时与结果。
 */
@Data
@TableName("sim_run_step")
public class SimRunStep {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    private Long instanceId;

    /** 环节序号（同实例内递增） */
    private Integer seq;

    /** 环节名（建档/挂号/接诊/发药…） */
    private String step;

    /** 执行岗位（收费员/医生/护士/药师…） */
    private String role;

    /** 调用接口路径 */
    private String path;

    private Integer httpStatus;
    private Integer bizCode;

    /** 告警级别：1 提示 / 2 警告 / 3 危急；普通业务环节为空。 */
    private Integer eventLevel;

    /** 结果：1-通过 0-未过 */
    private Integer ok;

    /** 耗时(毫秒) */
    private Long ms;

    /** 结果明细/断言说明 */
    private String message;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
}
