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
