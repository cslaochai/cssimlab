-- =====================================================================
-- 002 设备事件流水 + 环节告警级别
--
-- 背景：001 只存了业务链路实例/环节/快照/日聚合。设备侧的告警与状态事件
--       （泵余量不足/阻塞/掉电、监护仪生命体征异常、腕带出区、冷链超温、
--        机器人低电返航等）此前只走 MQTT 上报与 TDengine 曲线，MySQL 里
--       查不到历史事件，也无法回挂到对应业务实例。
--
-- 口径：
--   1) sim_device_event：通用设备事件流水，挂得到业务实例的 instance_id 写上，
--      挂不到的纯设备告警 instance_id 留空；高频曲线仍只走 TDengine，不进本表。
--   2) sim_run_step.event_level：设备来源的环节事件带告警级别（1 提示 / 2 警告 / 3 危急），
--      普通业务环节该列为空。
--
-- 字符集 utf8mb4；本脚本幂等，可重复执行。
-- =====================================================================

USE `hn_simlab`;

-- ----------------------------
-- 1) 设备事件流水
-- ----------------------------
CREATE TABLE IF NOT EXISTS `sim_device_event` (
    `id`           BIGINT       NOT NULL COMMENT '主键（雪花）',
    `device_id`    VARCHAR(64)  NOT NULL COMMENT '设备编号',
    `device_type`  VARCHAR(20)  NOT NULL COMMENT '设备类型：infusion/monitor/robot/...',
    `instance_id`  BIGINT       NULL COMMENT '关联业务实例 sim_run_instance.id；挂不到实例为空',
    `ref_no`       VARCHAR(64)  NULL COMMENT '关联业务单号（机器人配送单等）',
    `event_code`   VARCHAR(32)  NOT NULL COMMENT '事件码：NEAR_EMPTY/OCCLUSION/BATTERY_LOW/...',
    `event_level`  INT          NOT NULL DEFAULT 1 COMMENT '级别：1 提示 / 2 警告 / 3 危急',
    `detail`       VARCHAR(500) NULL COMMENT '事件明细',
    `extra_json`   TEXT         NULL COMMENT '事件附加维度 JSON（货物/座位/指标快照）',
    `event_time`   DATETIME     NOT NULL COMMENT '事件发生时间',
    `create_time`  DATETIME     NOT NULL COMMENT '记录时间',
    PRIMARY KEY (`id`),
    KEY `idx_sim_event_device` (`device_id`, `event_time`),
    KEY `idx_sim_event_instance` (`instance_id`),
    KEY `idx_sim_event_code` (`event_code`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='仿真设备事件流水';

-- ----------------------------
-- 2) 环节事件补告警级别（普通业务环节为空）
-- ----------------------------
ALTER TABLE `sim_run_step`
    ADD COLUMN `event_level` INT NULL COMMENT '告警级别：1 提示 / 2 警告 / 3 危急；普通业务环节为空'
    AFTER `biz_code`;
