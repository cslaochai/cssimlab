import axios from 'axios'
import { ElMessage } from 'element-plus'

const request = axios.create({
  baseURL: '/api',
  timeout: 30000,
  headers: {
    'Content-Type': 'application/json',
  },
})

// 全局错误提示同文案节流：一次轮询常并发多个请求，同一原因失败时只弹一次。
let lastErrorMessage = ''
let lastErrorAt = 0
const ERROR_DEDUP_MS = 2000

function notifyError(message) {
  const text = message || '操作失败，请稍后重试'
  const now = Date.now()
  if (text === lastErrorMessage && now - lastErrorAt < ERROR_DEDUP_MS) {
    return
  }
  lastErrorMessage = text
  lastErrorAt = now
  ElMessage.error(text)
}

function httpStatusFallback(status) {
  const map = {
    400: '请求参数不正确',
    403: '没有权限访问',
    404: '请求的资源不存在',
    405: '请求方法不支持',
    415: '请求媒体类型不支持',
    500: '系统繁忙，请稍后重试',
    502: '服务暂时不可用，请稍后重试',
    503: '服务暂时不可用，请稍后重试',
    504: '服务暂时不可用，请稍后重试',
  }
  return map[status] || `请求失败（${status}）`
}

// 响应拦截器：后端统一信封 { code, message, data }；code !== 200 视为业务失败。
// 轮询类请求在调用处传 { silent: true }，错误不弹框，由页面自行兜底展示。
request.interceptors.response.use(
  (response) => {
    const res = response.data
    // 仿真只读观察台的 status 类接口（/sim/status、/sim/journey/status 等）直接吐业务对象，
    // 没有 {code,message,data} 信封。这里补一层信封，页面统一按 res.data 取数。
    if (res && typeof res === 'object' && res.code === undefined && !Array.isArray(res)) {
      return { code: 200, message: 'success', data: res }
    }
    if (res.code !== 200) {
      const message = res.message || '操作失败'
      if (!response.config?.silent) {
        notifyError(message)
      }
      const err = new Error(message)
      err.code = res.code
      return Promise.reject(err)
    }
    return res
  },
  (error) => {
    const config = error.config || {}
    const silent = !!config.silent
    if (error.code === 'ERR_CANCELED' || error.name === 'CanceledError' || axios.isCancel?.(error)) {
      return Promise.reject(error)
    }
    const { response } = error
    if (response) {
      const { status, data } = response
      if (!silent) {
        notifyError(data?.message || httpStatusFallback(status))
      }
      return Promise.reject(error)
    }
    if (!silent) {
      notifyError(error.code === 'ECONNABORTED' ? '请求超时，请稍后重试' : '网络异常，请检查仿真后端是否启动')
    }
    return Promise.reject(error)
  },
)

export default request
