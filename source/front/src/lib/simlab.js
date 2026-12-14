// 仿真看板共用的标签映射与格式化工具，各页面统一口径，避免各写一份。

export const DEVICE_TYPE_LABEL = {
  monitor: '监护仪',
  infusion: '输液泵',
  robot: '物流机器人',
  uv: '空气消毒机',
  asset: '资产信标',
  baby: '婴儿标签',
  bed: '床垫传感器',
  coldchain: '冷链设备',
  dialysis: '血透机',
  env: '环境传感器',
  gas: '气体终端',
  cabinet: '智能柜',
  ct: 'CT',
  mri: 'MRI',
  dr: 'DR 拍片',
  ultrasound: '超声',
}

// 业务链路类型（留痕实例 biz_type）
export const BIZ_TYPE_LABEL = {
  OUTPATIENT: '门诊链路',
  INFUSION: '门诊输液',
  ROBOT: '机器人配送',
  INPATIENT: '住院',
  EMERGENCY: '急诊',
  OPERATION: '手术',
  SETTLEMENT: '财务结算',
  MEDPAY: 'DRG/医保结算',
  PHARMACY_STOCK: '药房库存巡检',
  PROCUREMENT: '采购需求巡检',
}

// 留痕实例状态
export const INSTANCE_STATUS_LABEL = {
  RUNNING: '在途',
  SUCCESS: '成功',
  ABORTED: '中断',
  CANCELLED: '已取消',
  INTERRUPTED: '重启遗留',
}

export function instanceStatusTag(s) {
  switch (s) {
    case 'SUCCESS': return 'success'
    case 'ABORTED': return 'danger'
    case 'CANCELLED': return 'info'
    case 'INTERRUPTED': return 'warning'
    default: return 'primary'
  }
}

// 影像设备阶段
export const IMAGING_STATE_LABEL = {
  IDLE: '待机',
  WARMING: '预热',
  SCANNING: '扫描中',
  PROCESSING: '图像后处理',
  ALARM: '告警',
}

export function imagingStateLabel(s) {
  return IMAGING_STATE_LABEL[s] || s || '—'
}

export const ROBOT_STATE_LABEL = {
  IDLE: '空闲',
  LOADING: '装车中',
  DELIVERING: '配送中',
  WAITING_ELEVATOR: '等电梯',
  SIGNING: '签收中',
  RETURNING: '返程中',
  CHARGING: '充电中',
  PAUSED: '已暂停',
  ALARM: '告警',
  OFFLINE: '离线',
  RUNNING: '运行中',
}

export function robotStateLabel(s) {
  return ROBOT_STATE_LABEL[s] || s || '—'
}

export function stateTagType(s) {
  if (s === 'IDLE') return 'success'
  if (s === 'CHARGING') return 'warning'
  if (s === 'ALARM') return 'danger'
  if (s === 'OFFLINE') return 'info'
  return 'primary'
}

export function orderTagType(label) {
  if (label === '已签收') return 'success'
  if (label === '已取消' || label === '异常') return 'danger'
  if (label === '配送中' || label === '已派单') return 'primary'
  return 'info'
}

export function batteryClass(batt) {
  if (batt == null) return ''
  if (batt < 30) return 'text-bad'
  if (batt < 50) return 'text-warn'
  return 'text-ok'
}

/** 秒数 → "x分y秒" / "y秒"，0 或空值返回 — */
export function fmtSec(s) {
  s = Number(s) || 0
  if (s <= 0) return '—'
  const m = Math.floor(s / 60)
  const r = Math.round(s % 60)
  return m > 0 ? `${m}分${r}秒` : `${r}秒`
}

/** 秒数 → 运行时长文案 */
export function fmtUptime(sec) {
  const v = Number(sec) || 0
  const h = Math.floor(v / 3600)
  const m = Math.floor((v % 3600) / 60)
  return h > 0 ? `${h}小时${m}分` : `${m}分钟`
}

export function shortOrderNo(no) {
  return no ? no.slice(-6) : '—'
}

// 设备告警级别：1 提示 / 2 警告 / 3 危急
export const EVENT_LEVEL_LABEL = { 1: '提示', 2: '警告', 3: '危急' }

export function eventLevelTag(level) {
  if (level === 3) return 'danger'
  if (level === 2) return 'warning'
  return 'info'
}

export function eventLevelLabel(level) {
  return EVENT_LEVEL_LABEL[level] || '—'
}
