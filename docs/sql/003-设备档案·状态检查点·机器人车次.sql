-- =====================================================================
-- 003 SimLab 设备状态持久化（hn_simlab）
--
-- 背景：此前 sim_device_snapshot 只存"当前态 + 指标"，重启后设备从初始态重来：
--       机器人在途的车次、装到一半的货、输液泵剩余液量、扫描进度全部丢失，
--       对应 HIS 单据还挂在"配送中/执行中"，车和床位被永久占住。
--
-- 本脚本做三件事：
--   1) sim_device_snapshot 扩列：补 phase（仿真阶段）、location、biz_ref_no、
--      checkpoint_json / checkpoint_at —— 设备每 10 秒 UPSERT，重启按 checkpoint 续跑；
--   2) 新增 sim_device_profile：设备基础信息（台账快照），HIS 拉不到台账时看板仍能显示型号/科室/位置；
--   3) 新增 sim_device_state_log：状态抽样曲线（每分钟一条，保留 30 天，按月清理）；
--   4) 新增 sim_robot_trip / sim_robot_trip_task：机器人"车次 + 子任务"，支持一车多单的
--      合单配送（一趟装多个科室的箱子、按楼层顺序逐站签收），也是续跑的落点。
--
-- 边界：本表只存仿真侧状态，不存 HIS 业务单据；配送单正本仍在 hn_biz_his。
-- 执行账号需 hn_simlab 的 DDL 权限。回滚见文件末尾。
-- =====================================================================

USE `hn_simlab`;

-- ----------------------------
-- 1) 当前态扩列：仿真阶段 + 续跑检查点
-- ----------------------------
ALTER TABLE `sim_device_snapshot`
    ADD COLUMN `phase`           VARCHAR(24)  NULL COMMENT '仿真阶段：IDLE/LOADING/DELIVERING/WAITING_ELEVATOR/SIGNING/RETURNING/SCANNING/INFUSING…' AFTER `state`,
    ADD COLUMN `location`        VARCHAR(80)  NULL COMMENT '当前位置（床位/病区/电梯厅/检查室）' AFTER `phase`,
    ADD COLUMN `biz_ref_no`      VARCHAR(64)  NULL COMMENT '当前业务单号（机器人配送单/检查单/输液单）' AFTER `location`,
    ADD COLUMN `checkpoint_json` TEXT         NULL COMMENT '续跑检查点 JSON（阶段截止时间、节点、在车箱数、载重、任务队列…）' AFTER `metrics_json`,
    ADD COLUMN `checkpoint_at`   DATETIME     NULL COMMENT '检查点写入时间（重启时按此判断是否可信）' AFTER `checkpoint_json`,
    ADD KEY `idx_sim_snapshot_type_state` (`device_type`, `state`);

-- ----------------------------
-- 2) 设备基础信息（台账快照，一台一行）
-- ----------------------------
CREATE TABLE IF NOT EXISTS `sim_device_profile` (
    `id`           BIGINT       NOT NULL COMMENT '主键（雪花）',
    `device_id`    VARCHAR(64)  NOT NULL COMMENT '设备编号',
    `device_type`  VARCHAR(24)  NOT NULL COMMENT '设备类型：robot/infusion/monitor/bed/ct/mri/dr/ultrasound/…',
    `device_name`  VARCHAR(120) NULL COMMENT '台账登记名',
    `dept_name`    VARCHAR(100) NULL COMMENT '归属科室',
    `location`     VARCHAR(120) NULL COMMENT '安装位置/授权区域',
    `bed_no`       VARCHAR(40)  NULL COMMENT '固定床位号（床垫/床旁设备专用）',
    `equipment_id` BIGINT       NULL COMMENT '资产标签绑定的资产ID（仅信标类）',
    `power_type`   VARCHAR(20)  NULL COMMENT '供电方式：mains/mains_backup/battery/battery_dock',
    `spec_json`    TEXT         NULL COMMENT '能力/额定参数 JSON：额载、箱位、扫描时长、流量范围…',
    `source`       VARCHAR(20)  NOT NULL DEFAULT 'HIS_ROSTER' COMMENT '来源：HIS_ROSTER/FALLBACK/EXTRA',
    `roster_time`  DATETIME     NULL COMMENT '本次台账同步时间',
    `first_online` DATETIME     NULL COMMENT '首次上线时间',
    `last_online`  DATETIME     NULL COMMENT '最近上线时间',
    `create_time`  DATETIME     NOT NULL COMMENT '创建时间',
    `update_time`  DATETIME     NOT NULL COMMENT '更新时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_sim_profile_device` (`device_id`),
    KEY `idx_sim_profile_type_dept` (`device_type`, `dept_name`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='仿真设备基础信息（台账快照）';

-- ----------------------------
-- 3) 状态抽样曲线（每分钟一条，热表在 sim_device_snapshot）
-- ----------------------------
CREATE TABLE IF NOT EXISTS `sim_device_state_log` (
    `id`           BIGINT       NOT NULL COMMENT '主键（雪花）',
    `device_id`    VARCHAR(64)  NOT NULL COMMENT '设备编号',
    `device_type`  VARCHAR(24)  NOT NULL COMMENT '设备类型',
    `dept_name`    VARCHAR(100) NULL COMMENT '科室（冗余，看板按时段按科室聚合，不再回查 profile）',
    `state`        VARCHAR(20)  NOT NULL DEFAULT '' COMMENT '对外状态',
    `phase`        VARCHAR(24)  NULL COMMENT '仿真阶段',
    `battery`      INT          NULL COMMENT '电量百分比',
    `metrics_json` TEXT         NULL COMMENT '当刻关键指标 JSON',
    `log_time`     DATETIME     NOT NULL COMMENT '采样时间',
    PRIMARY KEY (`id`),
    KEY `idx_sim_stat_device_time` (`device_id`, `log_time`),
    KEY `idx_sim_stat_type_time` (`device_type`, `log_time`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='仿真设备状态抽样曲线（保留 30 天）';

-- ----------------------------
-- 4) 机器人车次（一趟配送：可含多个子任务，合单时 task_count > 1）
-- ----------------------------
CREATE TABLE IF NOT EXISTS `sim_robot_trip` (
    `id`             BIGINT       NOT NULL COMMENT '主键（雪花）',
    `trip_no`        VARCHAR(40)  NOT NULL COMMENT '车次号：TRIP+yyyyMMdd+机器人序号+趟次',
    `robot_id`       VARCHAR(64)  NOT NULL COMMENT '机器人编号',
    `status`         VARCHAR(16)  NOT NULL DEFAULT 'RUNNING' COMMENT 'RUNNING/FINISHED/ABORTED',
    `task_count`     INT          NOT NULL DEFAULT 1 COMMENT '本车次子任务数（合单>1）',
    `total_load_kg`  DECIMAL(8,1) NULL COMMENT '本车次总载重',
    `dest_floors`    VARCHAR(40)  NULL COMMENT '送达楼层序列：6F>10F>12F',
    `current_seq`    INT          NOT NULL DEFAULT 1 COMMENT '当前执行到第几个子任务',
    `checkpoint_json` TEXT        NULL COMMENT '车次检查点（当前站、在车箱数、剩余载重、阶段截止时间）',
    `started_at`     DATETIME     NOT NULL COMMENT '发车时间',
    `finished_at`    DATETIME     NULL COMMENT '收车时间',
    `create_time`    DATETIME     NOT NULL COMMENT '创建时间',
    `update_time`    DATETIME     NOT NULL COMMENT '更新时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_sim_trip_no` (`trip_no`),
    KEY `idx_sim_trip_robot_status` (`robot_id`, `status`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='机器人车次（一趟配送，可含多单）';

CREATE TABLE IF NOT EXISTS `sim_robot_trip_task` (
    `id`           BIGINT       NOT NULL COMMENT '主键（雪花）',
    `trip_id`      BIGINT       NOT NULL COMMENT '所属车次 sim_robot_trip.id',
    `seq`          INT          NOT NULL DEFAULT 1 COMMENT '车次内顺序（按楼层升序/优先级排）',
    `order_no`     VARCHAR(64)  NOT NULL COMMENT 'HIS 配送单号（正本在 hn_biz_his）',
    `from_station` VARCHAR(80)  NULL COMMENT '取货站点',
    `to_station`   VARCHAR(80)  NULL COMMENT '送达站点',
    `dest_floor`   INT          NULL COMMENT '目标楼层',
    `box_count`    INT          NOT NULL DEFAULT 1 COMMENT '箱数',
    `load_kg`      DECIMAL(8,1) NULL COMMENT '本单载重',
    `priority`     INT          NOT NULL DEFAULT 1 COMMENT '1常规/2批量/3急送',
    `status`       VARCHAR(16)  NOT NULL DEFAULT 'WAIT' COMMENT 'WAIT待装/LOADED已装/DELIVERING在途/SIGNED已签收/ABORTED',
    `signer`       VARCHAR(64)  NULL COMMENT '签收人',
    `sign_at`      DATETIME     NULL COMMENT '签收时间',
    `create_time`  DATETIME     NOT NULL COMMENT '创建时间',
    `update_time`  DATETIME     NOT NULL COMMENT '更新时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_sim_trip_task_seq` (`trip_id`, `seq`),
    UNIQUE KEY `uk_sim_trip_task_order` (`order_no`),
    KEY `idx_sim_trip_task_status` (`status`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='机器人车次子任务（一车多单逐站签收）';

-- 清理策略（建议用事件调度器或运维巡检执行）：
--   DELETE FROM sim_device_state_log WHERE log_time < DATE_SUB(NOW(), INTERVAL 30 DAY);
--   DELETE FROM sim_robot_trip     WHERE status <> 'RUNNING' AND finished_at < DATE_SUB(NOW(), INTERVAL 60 DAY);
--
-- 回滚：
--   DROP TABLE IF EXISTS sim_robot_trip_task, sim_robot_trip, sim_device_state_log, sim_device_profile;
--   ALTER TABLE sim_device_snapshot
--     DROP COLUMN phase, DROP COLUMN location, DROP COLUMN biz_ref_no,
--     DROP COLUMN checkpoint_json, DROP COLUMN checkpoint_at, DROP KEY idx_sim_snapshot_type_state;
