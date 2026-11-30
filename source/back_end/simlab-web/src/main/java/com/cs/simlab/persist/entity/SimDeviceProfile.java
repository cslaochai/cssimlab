package com.cs.simlab.persist.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 设备基础信息（sim_device_profile）：HIS 台账的一份仿真侧快照。
 *
 * <p>为什么要存而不是每次回查 HIS：HIS 不可达时看板仍要显示"这台是 CT、在放射科 3 号机房、
 * 额定扫描 12 分钟"，排查时也不用翻 HIS 台账；台账变更时按设备号覆盖更新。
 */
@Data
@TableName("sim_device_profile")
public class SimDeviceProfile {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    private String deviceId;
    private String deviceType;
    private String deviceName;
    private String deptName;
    private String location;
    private String bedNo;
    private Long equipmentId;
    private String powerType;

    /** 能力/额定参数 JSON：额载、箱位、扫描时长、流量范围… */
    private String specJson;

    /** 来源：HIS_ROSTER / FALLBACK / EXTRA */
    private String source;

    private LocalDateTime rosterTime;
    private LocalDateTime firstOnline;
    private LocalDateTime lastOnline;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;
}

