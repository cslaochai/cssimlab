import request from './request'

// ── 顶层业务引擎 ────────────────────────────────────────────

export const getEngineStatus = () => request.get('/sim/status', { silent: true })
export const startEngine = (params) => request.post('/sim/start', null, { params })
export const stopEngine = () => request.post('/sim/stop')

// ── 门诊链路 ────────────────────────────────────────────────

export const getJourneyStatus = () => request.get('/sim/journey/status', { silent: true })
export const startJourney = (params) => request.post('/sim/journey/start', null, { params })
export const stopJourney = () => request.post('/sim/journey/stop')

// ── 急诊动线（只读观察，阶段推进由后端定时巡检完成） ─────────

export const getEmergencyStatus = () => request.get('/sim/emergency/status', { silent: true })

// ── 输液室 ──────────────────────────────────────────────────

export const getInfusionStatus = () => request.get('/sim/infusion/status', { silent: true })
export const getInfusionRoom = () => request.get('/sim/infusion/room', { silent: true })
export const startInfusion = (minutes = 0) => request.post('/sim/infusion/start', null, { params: { minutes } })
export const stopInfusion = () => request.post('/sim/infusion/stop')

// ── 物流机器人调度 ──────────────────────────────────────────

export const getRobotStatus = () => request.get('/sim/robotDispatch/status', { silent: true })
export const getRobotMetrics = () => request.get('/sim/robotDispatch/metrics', { silent: true })
export const startRobotDispatch = (minutes = 0) =>
  request.post('/sim/robotDispatch/start', null, { params: { minutes } })
export const stopRobotDispatch = () => request.post('/sim/robotDispatch/stop')

// ── 设备遥测 ────────────────────────────────────────────────
export const getDeviceList = (type) => request.get('/sim/device/list', { params: { type }, silent: true })
export const getBatteryDevices = () => request.get('/sim/device/battery', { silent: true })
export const forceBattery = (device, pct) => request.post('/sim/device/battery/force', null, { params: { device, pct } })
export const replaceBattery = (device, operator) =>
  request.post('/sim/device/battery/replace', null, { params: { device, operator } })
export const setMains = (device, mains) => request.post('/sim/device/power', null, { params: { device, mains } })
export const adoptDevice = (params) => request.post('/sim/device/adopt', null, { params })
export const syncBindings = () => request.post('/sim/device/bind/sync')
export const swapDevice = (params) => request.post('/sim/device/swap/run', null, { params })

// ── 跑批用例（边例 / 闭环 / 专项链） ─────────────────────────

export const runJourneyOnce = () => request.post('/sim/journey/once')
export const runJourneyEdge = () => request.post('/sim/journey/edge')
export const runFinanceEdge = () => request.post('/sim/journey/edge/finance')
export const runMoneyEdge = () => request.post('/sim/journey/edge/money')
export const runPharmacyEdge = () => request.post('/sim/journey/edge/pharmacy')
export const runMedtechEdge = () => request.post('/sim/journey/edge/medtech')
export const runInpatientEdge = () => request.post('/sim/journey/edge/inpatient')
export const runInpatientDay = (count = 1) => request.post('/sim/journey/inpatient/day', null, { params: { count } })
export const runDeathCert = () => request.post('/sim/death/cert/run')
export const runDeath = () => request.post('/sim/death/run')
export const enrollInsurance = () => request.post('/sim/insurance/enroll')
export const getInsuranceBoard = () => request.get('/sim/insurance/board', { silent: true })
export const getLoopList = () => request.get('/sim/loop/list', { silent: true })
export const runLoop = (code) => request.post(`/sim/loop/${code}`)

// ── 影像链路（只读） ────────────────────────────────────────

export const getImagingSod = (limit = 15) =>
  request.get('/sim/imaging/sod', { params: { limit }, silent: true })

// ── 留痕追溯（只读） ────────────────────────────────────────

export const getTraceInstances = (params) => request.get('/sim/trace/instances', { params, silent: true })
export const getTraceInstance = (id) => request.get(`/sim/trace/instances/${id}`, { silent: true })
export const getTraceDaily = (params) => request.get('/sim/trace/daily', { params, silent: true })
export const getTraceEvents = (params) => request.get('/sim/trace/events', { params, silent: true })
