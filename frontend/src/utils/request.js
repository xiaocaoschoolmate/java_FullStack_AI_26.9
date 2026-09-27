/**
 * Axios 封装
 *
 * 功能：
 *   1. 请求拦截器：自动注入 Token、添加 TraceID
 *   2. 响应拦截器：统一错误处理、Token 过期刷新
 *   3. 请求/响应日志（开发环境）
 *   4. 取消重复请求
 */
import axios from 'axios'
import { ElMessage } from 'element-plus'
import { useUserStore } from '@/stores/user'

// 创建 axios 实例
const request = axios.create({
  baseURL: '/api',
  timeout: 30000,
  headers: {
    'Content-Type': 'application/json'
  }
})

// 存储正在进行的请求（用于取消重复请求）
const pendingMap = new Map()

/**
 * 生成请求唯一 key
 */
function getRequestKey(config) {
  return `${config.method}&${config.url}&${JSON.stringify(config.params)}&${JSON.stringify(config.data)}`
}

/**
 * 添加 pending 请求
 */
function addPending(config) {
  const key = getRequestKey(config)
  config.cancelToken = config.cancelToken || new axios.CancelToken(cancel => {
    if (!pendingMap.has(key)) {
      pendingMap.set(key, cancel)
    }
  })
}

/**
 * 移除 pending 请求
 */
function removePending(config) {
  const key = getRequestKey(config)
  if (pendingMap.has(key)) {
    const cancel = pendingMap.get(key)
    cancel('请求被取消：重复请求')
    pendingMap.delete(key)
  }
}

// ========== 请求拦截器 ==========
request.interceptors.request.use(
  config => {
    // 1. 取消重复请求
    removePending(config)
    addPending(config)

    // 2. 注入 Token
    const userStore = useUserStore()
    if (userStore.token) {
      config.headers.Authorization = `Bearer ${userStore.token}`
    }

    // 3. 添加 TraceID（链路追踪）
    config.headers['X-Trace-Id'] = generateTraceId()

    // 4. 开发环境打印请求日志
    if (import.meta.env.DEV) {
      console.log(`[Request] ${config.method?.toUpperCase()} ${config.url}`, config.params || config.data)
    }

    return config
  },
  error => {
    console.error('[Request Error]', error)
    return Promise.reject(error)
  }
)

// ========== 响应拦截器 ==========
request.interceptors.response.use(
  response => {
    // 移除 pending 请求
    removePending(response.config)

    // 开发环境打印响应日志
    if (import.meta.env.DEV) {
      console.log(`[Response] ${response.config.url}`, response.data)
    }

    const res = response.data

    // 业务成功
    if (res.success || res.code === 0) {
      return res.data
    }

    // 业务错误
    handleBusinessError(res.code, res.message)
    return Promise.reject(new Error(res.message || '请求失败'))
  },
  error => {
    // 移除 pending 请求
    if (error.config) {
      removePending(error.config)
    }

    // 取消请求不报错
    if (axios.isCancel(error)) {
      return Promise.reject(error)
    }

    // HTTP 错误
    handleHttpError(error.response)
    return Promise.reject(error)
  }
)

/**
 * 处理业务错误
 */
function handleBusinessError(code, message) {
  switch (code) {
    case 401:
      ElMessage.error('登录已过期，请重新登录')
      // ⚠️ 这里只能「清本地」，不能调 userStore.logout()：
      //    logout() 会再发一次登出请求 → 又 401 → 递归。
      useUserStore().clearLocal()
      if (!window.location.pathname.startsWith('/login')) {
        window.location.href = '/login'
      }
      break
    case 403:
      ElMessage.error('没有权限执行此操作')
      break
    case 429:
      ElMessage.warning('操作太频繁，请稍后再试')
      break
    default:
      ElMessage.error(message || '请求失败')
  }
}

/**
 * 处理 HTTP 错误
 */
function handleHttpError(response) {
  if (!response) {
    ElMessage.error('网络异常，请检查网络连接')
    return
  }
  const status = response.status
  const msgMap = {
    400: '请求参数错误',
    401: '未授权，请重新登录',
    403: '拒绝访问',
    404: '请求的资源不存在',
    500: '服务器内部错误',
    502: '网关错误',
    503: '服务暂不可用',
    504: '网关超时'
  }
  ElMessage.error(msgMap[status] || `请求失败 (${status})`)
}

/**
 * 生成 TraceID
 */
function generateTraceId() {
  return 'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'.replace(/[xy]/g, c => {
    const r = Math.random() * 16 | 0
    return (c === 'x' ? r : (r & 0x3 | 0x8)).toString(16)
  })
}

export default request
