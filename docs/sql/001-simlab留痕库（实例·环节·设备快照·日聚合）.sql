-- =====================================================================
-- 001 SimLab 仿真留痕库（hn_simlab）
--
-- 背景：此前仿真状态全部在内存（在途会话、计数器、失败记录、设备运行态），
--       进程重启即清空，上一次跑到哪一环、断在什么原因都查不到；在途流程
--       重启后也可能被重复申请。本脚本把仿真侧自己的留痕落到独立库：
--         1) sim_run_instance   链路实例：一条门诊/输液/住院/机器人配送的生命周期；
--         2) sim_run_step       环节事件：实例下每一步的岗位、接口、耗时、业务码、结果；
--         3) sim_device_snapshot 设备当前态快照：变更点落库，高频遥测仍走 TDengine，不重复存；
--         4) sim_metric_daily   日聚合：漏斗计数与成功/异常/TPS，重启后累计值可恢复。
--
-- 边界：本库只存仿真留痕，不存 HIS 业务单据；机器人配送单等业务数据仍在 hn_biz_his。
-- 口径对标压测/仿真平台的 run → step → metrics 三层模型（PTS / 派单仿真）。
--
-- 字符集 utf8mb4；执行账号需有建库权限。回滚：DROP DATABASE hn_simlab;
-- =====================================================================

CREATE DATABASE IF NOT EXISTS `hn_simlab`
    DEFAULT CHARACTER SET utf8mb4
    DEFAULT COLLATE utf8mb4_general_ci;

USE `hn_simlab`;

-- ----------------------------
-- 1) 链路实例
-- ----------------------------
CREATE TABLE IF NOT EXISTS `sim_run_instance` (
    `id`               BIGINT       NOT NULL COMMENT '主键（雪花）',
    `run_no`           VARCHAR(40)  NOT NULL COMMENT '实例号（SIM+链路类型+yyyyMMdd+序列）',
    `biz_type`         VARCHAR(20)  NOT NULL COMMENT '链路类型：OUTPATIENT门诊/INFUSION输液/ROBOT机器人/INPATIENT住院/EMERGENCY急诊/OPERATION手术',
    `title`            VARCHAR(200) NOT NULL DEFAULT '' COMMENT '实例标题（患者/货物/单号快照）',
    `patient_id`       BIGINT       NULL COMMENT 'HIS 患者主键快照',
    `patient_name`     VARCHAR(64)  NULL COMMENT '患者姓名快照',
    `dept_id`          BIGINT       NULL COMMENT '科室主键快照',
    `dept_name`        VARCHAR(100) NULL COMMENT '科室名称快照',
    `doctor_name`      VARCHAR(64)  NULL COMMENT '接诊/负责人员姓名快照',
    `ref_no`           VARCHAR(64)  NULL COMMENT '关联 HIS 单号（挂号/输液单/配送单等）',
    `status`           VARCHAR(16)  NOT NULL DEFAULT 'RUNNING' COMMENT '状态：RUNNING在途/SUCCESS成功/ABORTED/CANCELLED/INTERRUPTED重启遗留',
    `stage`            VARCHAR(32)  NOT NULL DEFAULT '' COMMENT '当前/最后环节',
    `next_action`      VARCHAR(32)  NULL COMMENT '下一步待办：待换水/待巡视/待拔针/待缴费等',
    `idempotency_key`  VARCHAR(128) NOT NULL COMMENT '业务幂等键：同一业务单唯一；在途复用，HIS仍在院的终态住院单补纳时重开原行',
    `total_sec`        INT          NULL COMMENT '全程用时(秒)',
    `fail_reason`      VARCHAR(500) NULL COMMENT '中断/失败原因',
    `detail_json`      TEXT         NULL COMMENT '关联 HIS 主键与上下文快照 JSON',
    `start_time`       DATETIME     NOT NULL COMMENT '实例发起时间',
    `end_time`         DATETIME     NULL COMMENT '实例结束时间',
    `create_time`      DATETIME     NOT NULL COMMENT '创建时间',
    `update_time`      DATETIME     NOT NULL COMMENT '更新时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_sim_instance_run_no` (`run_no`),
    UNIQUE KEY `uk_sim_instance_idem` (`idempotency_key`),
    KEY `idx_sim_instance_status` (`status`),
    KEY `idx_sim_instance_type_start` (`biz_type`, `start_time`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='仿真链路实例';

-- ----------------------------
-- 2) 环节事件
-- ----------------------------
CREATE TABLE IF NOT EXISTS `sim_run_step` (
    `id`          BIGINT       NOT NULL COMMENT '主键（雪花）',
    `instance_id` BIGINT       NOT NULL COMMENT '所属实例 sim_run_instance.id',
    `seq`         INT          NOT NULL DEFAULT 1 COMMENT '环节序号（同实例内递增）',
    `step`        VARCHAR(32)  NOT NULL COMMENT '环节名（建档/挂号/接诊/发药…）',
    `role`        VARCHAR(32)  NULL COMMENT '执行岗位（收费员/医生/护士/药师…）',
    `path`        VARCHAR(200) NULL COMMENT '调用接口路径',
    `http_status` INT          NULL COMMENT 'HTTP 状态码',
    `biz_code`    INT          NULL COMMENT 'HIS 业务码',
    `ok`          TINYINT      NOT NULL DEFAULT 0 COMMENT '结果：1-通过 0-未过',
    `ms`          BIGINT       NOT NULL DEFAULT 0 COMMENT '耗时(毫秒)',
    `message`     VARCHAR(500) NULL COMMENT '结果明细/断言说明',
    `create_time` DATETIME     NOT NULL COMMENT '记录时间',
    PRIMARY KEY (`id`),
    KEY `idx_sim_step_instance` (`instance_id`, `seq`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='仿真链路环节事件';

-- ----------------------------
-- 3) 设备当前态快照（按设备号 UPSERT，不存高频曲线）
-- ----------------------------
CREATE TABLE IF NOT EXISTS `sim_device_snapshot` (
    `id`           BIGINT       NOT NULL COMMENT '主键（雪花）',
    `device_id`    VARCHAR(64)  NOT NULL COMMENT '设备编号',
    `device_type`  VARCHAR(20)  NOT NULL COMMENT '设备类型：monitor/infusion/robot/ct/mri/dr/ultrasound/…',
    `state`        VARCHAR(20)  NOT NULL DEFAULT '' COMMENT '设备状态',
    `power_type`   VARCHAR(20)  NULL COMMENT '供电方式：MAINS市电/BATTERY电池/RECHARGEABLE换电',
    `battery`      INT          NULL COMMENT '电量百分比（无电池设备为空）',
    `metrics_json` TEXT         NULL COMMENT '关键指标快照 JSON（血压/心率/扫描进度/管电压…）',
    `last_report`  DATETIME     NULL COMMENT '最近上报时间',
    `update_time`  DATETIME     NOT NULL COMMENT '更新时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_sim_snapshot_device` (`device_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='仿真设备当前态快照';

-- ----------------------------
-- 4) 日聚合（按天 × 链路 × 指标键）
-- ----------------------------
CREATE TABLE IF NOT EXISTS `sim_metric_daily` (
    `id`           BIGINT       NOT NULL COMMENT '主键（雪花）',
    `stat_date`    DATE         NOT NULL COMMENT '统计日期',
    `biz_type`     VARCHAR(20)  NOT NULL COMMENT '链路类型',
    `metric_key`   VARCHAR(32)  NOT NULL COMMENT '指标键：total/ok/bizError/httpError/funnel_xxx…',
    `metric_value` BIGINT       NOT NULL DEFAULT 0 COMMENT '指标值',
    `extra_json`   TEXT         NULL COMMENT '附加维度 JSON（漏斗分项等）',
    `create_time`  DATETIME     NOT NULL COMMENT '创建时间',
    `update_time`  DATETIME     NOT NULL COMMENT '更新时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_sim_daily_key` (`stat_date`, `biz_type`, `metric_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='仿真指标日聚合';
