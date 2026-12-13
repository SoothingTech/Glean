import axios, {
  type AxiosRequestConfig,
  type AxiosResponse,
  type InternalAxiosRequestConfig,
} from 'axios'
import { ElMessage } from 'element-plus'
import type { ApiEnvelope, ApiErrorBody, Tokens } from '../types/api'

const TOKEN_KEY = 'glean.tokens'
const DEVICE_KEY = 'glean.deviceId'
/** 开发期由 Vite 代理转发到 8080，生产同源部署 */
const API_BASE_URL = '/api/v1'

/** 业务错误：携带后端错误码，页面据此决定提示文案 */
export class ApiError extends Error {
  code: string

  constructor(code: string, message: string) {
    super(message)
    this.code = code
  }
}

/** 错误码文案。与后端 5.8.1 定义一致 */
const CODE_MESSAGES: Record<string, string> = {
  E1001: '该来源暂不支持，可转发给助手',
  E1002: '文件过大，请压缩后重试',
  E1003: '重复消息已静默去重',
  E1004: '机器人已离线，可手动投递',
  E1005: '外部推理服务未启动或无法连接，请确认推理服务已运行（默认 127.0.0.1:8001）',
  E1006: 'QQBot 登录失败，请检查 AppID / AppSecret',
  // E2xxx 任务中心（与 server common/ErrorCodes.java 的注释逐字对应）
  E2001: '任务不存在或无权访问',
  E2002: '抽取结果不合法',
  E2003: '任务字段校验失败',
  E2004: '撤销窗口已过期',
  E2005: '模型不可用，已降级为规则抽取',
  E2006: '任务状态已变化，请刷新',
  E2007: '尚未启用大模型或未配置 API Key，请前往「权限控制 → 大模型管理」配置',
  E2008: '该待办正在 AI 优化中，请稍候',
  E2009: '该待办没有可还原的原始记录',
  // E3xxx 排程引擎（与 server common/ErrorCodes.java 的注释逐字对应）
  E3001: '排程无解：当前没有可用时段',
  E3002: '方案不存在或已被取代',
  E3003: '该时段已被另一条安排占用',
  E3004: 'AI 排程预览已过期，请重新生成',
  E3005: '没有可撤回的 AI 排程记录',
  E3006: 'AI 智能排程生成失败，日程未被修改',
  // E4xxx 提醒服务
  E4001: '提醒不存在或无权访问',
  E4002: '提醒已取消，不能再确认',
  E5001: '登录已失效，请重新登录',
  E5002: '无权访问该资源',
  E5003: '数据已被其他设备修改，请刷新',
  E5004: '重复提交，请刷新后重试',
  E5005: '授权级别不足，请先调整授权',
  E5006: '验证码错误或已过期',
  // 公共段：未预期内部错误（批量操作逐条兜底会用到）；与后端 ErrorCodes.E9000 对应
  E9000: '服务内部错误，请稍后重试',
  E9001: '输入不合法，请检查后重试',
  E9003: '操作过于频繁，请稍后再试',
}

export function loadTokens(): Tokens | null {
  const raw = localStorage.getItem(TOKEN_KEY)
  if (!raw) return null
  try {
    return JSON.parse(raw) as Tokens
  } catch {
    localStorage.removeItem(TOKEN_KEY)
    return null
  }
}

export function saveTokens(tokens: Tokens): void {
  localStorage.setItem(TOKEN_KEY, JSON.stringify(tokens))
}

export function clearTokens(): void {
  localStorage.removeItem(TOKEN_KEY)
}

/** 浏览器端稳定设备标识，对应 JWT 的 dev claim */
export function ensureDeviceId(): string {
  let id = localStorage.getItem(DEVICE_KEY)
  if (!id) {
    id = `web-${Math.random().toString(36).slice(2, 10)}`
    localStorage.setItem(DEVICE_KEY, id)
  }
  return id
}

let unauthorizedHandler: (() => void) | null = null

/** 刷新令牌也失败时由路由层接管：清状态并回登录页 */
export function onUnauthorized(handler: () => void): void {
  unauthorizedHandler = handler
}

const http = axios.create({
  baseURL: API_BASE_URL,
  timeout: 15000,
})

http.interceptors.request.use((config: InternalAxiosRequestConfig) => {
  const tokens = loadTokens()
  if (tokens?.accessToken) {
    config.headers.Authorization = `Bearer ${tokens.accessToken}`
  }
  return config
})

let refreshing: Promise<string | null> | null = null

/**
 * 用 refreshToken 换新的 accessToken。
 * 后端实现了「设备撤销水位」：登出或远程下线后刷新同样返回 401，此时不再重试，直接回登录页。
 */
function refreshAccessToken(): Promise<string | null> {
  if (refreshing) return refreshing

  const task = (async () => {
    const tokens = loadTokens()
    if (!tokens?.refreshToken) return null
    try {
      const response = await axios.post<ApiEnvelope<Tokens>>(
        `${API_BASE_URL}/auth/refresh`,
        { refreshToken: tokens.refreshToken },
        { timeout: 15000 },
      )
      const next = response.data.data
      saveTokens(next)
      return next.accessToken
    } catch {
      clearTokens()
      return null
    }
  })()

  refreshing = task
  task.finally(() => {
    if (refreshing === task) refreshing = null
  })
  return task
}

interface RetryableConfig extends InternalAxiosRequestConfig {
  _retried?: boolean
}

function isPublicAuthEndpoint(url?: string): boolean {
  return url === '/auth/login' || url === '/auth/refresh' || url === '/auth/sms-code'
}

http.interceptors.response.use(
  (response: AxiosResponse) => response,
  async (error) => {
    if (!error.response) {
      throw new ApiError('NETWORK', '无法连接服务器，请确认后端已启动（localhost:8080）')
    }

    const status = error.response.status as number
    const body = error.response.data as ApiErrorBody | undefined
    const config = error.config as RetryableConfig | undefined

    if (status === 401 && config && !config._retried && !isPublicAuthEndpoint(config.url)) {
      config._retried = true
      const token = await refreshAccessToken()
      if (token) {
        config.headers.Authorization = `Bearer ${token}`
        return http.request(config)
      }
      unauthorizedHandler?.()
      throw new ApiError('E5001', CODE_MESSAGES.E5001)
    }

    const code = body?.code ?? `HTTP_${status}`
    const fallback = status >= 500 ? '服务暂时不可用，请稍后重试' : `请求失败（${status}）`
    /*
     * 文案优先级：后端文案 > 本地映射 > 兜底。
     * 后端文案更具体（"接口不存在：/api/v1/nope"、"标题长度需在 1..60 之间"），
     * 本地映射只作为缺失时的兜底。两个例外：
     * - E9000 是未预期异常，后端文案可能含内部细节，统一用通用文案；
     * - E5001 是鉴权提示，由前端在刷新失败时统一给出。
     */
    const preferServerMessage =
      Boolean(body?.message) && code !== 'E9000' && code !== 'E5001'
    const message = preferServerMessage
      ? (body?.message as string)
      : (CODE_MESSAGES[code] ?? body?.message ?? fallback)
    throw new ApiError(code, message)
  },
)

/** 统一请求入口：解开 {code,data} 包封，只返回 data */
export async function api<T>(config: AxiosRequestConfig): Promise<T> {
  const response = await http.request<ApiEnvelope<T>>(config)
  // 204 无响应体（心跳、登出、下线等），直接视为成功
  if (response.status === 204) return undefined as T
  const envelope = response.data
  if (envelope.code !== '0') {
    const body = response.data as unknown as ApiErrorBody
    throw new ApiError(envelope.code, body.message || CODE_MESSAGES[envelope.code] || '请求失败')
  }
  return envelope.data
}

/** 二进制下载（用于加密附件解密后预览/下载，自动携带 Bearer 与 401 刷新） */
export async function apiBlob(url: string): Promise<Blob> {
  const response = await http.request<Blob>({ url, method: 'get', responseType: 'blob' })
  return response.data
}

export function notifyError(error: unknown): void {
  ElMessage.error(error instanceof ApiError ? error.message : '操作失败，请稍后重试')
}