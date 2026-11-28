import axios, {
  type AxiosRequestConfig,
  type AxiosResponse,
  type InternalAxiosRequestConfig,
} from 'axios'
import type { ApiEnvelope, ApiErrorBody, Tokens } from '../types/api'

const TOKEN_KEY = 'glean.tokens'
const DEVICE_KEY = 'glean.deviceId'

export interface HttpClientConfig {
  /** 动态返回不含尾斜杠的后端服务根地址（如 http://192.168.1.10:8080；代理模式返回空串） */
  getServerOrigin?: () => string
  /** 设备标识前缀，PC 默认 web，移动端为 android */
  devicePrefix?: string
  /** UI 层错误提示回调（PC 注入 ElMessage.error，Mobile 注入 Vant showToast） */
  onNotifyError?: (message: string, error: unknown) => void
}

const httpConfig: HttpClientConfig = {
  devicePrefix: 'web',
}

/** 注入端侧运行时配置（动态服务器地址、设备前缀与弹窗提示） */
export function configureHttp(options: HttpClientConfig): void {
  Object.assign(httpConfig, options)
}

export function resolveServerOrigin(): string {
  const raw = httpConfig.getServerOrigin?.() ?? ''
  return raw.trim().replace(/\/+$/, '')
}

export function resolveApiBaseUrl(): string {
  const origin = resolveServerOrigin()
  return origin ? `${origin}/api/v1` : '/api/v1'
}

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
  E1002: '文件过大（超过 10 MB），请压缩后重试',
  E1003: '重复消息已静默去重',
  E1004: '机器人已离线，可手动投递',
  E5001: '登录已失效，请重新登录',
  E5002: '无权访问该资源',
  E5003: '数据已被其他设备修改，请刷新',
  E5004: '重复提交，请刷新后重试',
  E5005: '授权级别不足，请先调整授权',
  E5006: '验证码错误或已过期',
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

/** 端侧稳定设备标识，对应 JWT 的 dev claim */
export function ensureDeviceId(prefix?: string): string {
  let id = localStorage.getItem(DEVICE_KEY)
  if (!id) {
    const resolvedPrefix = prefix ?? httpConfig.devicePrefix ?? 'web'
    id = `${resolvedPrefix}-${Math.random().toString(36).slice(2, 10)}`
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
  timeout: 15000,
})

http.interceptors.request.use((config: InternalAxiosRequestConfig) => {
  // 每次请求动态读取最新 serverBaseUrl，App 内修改服务器地址后立即生效
  config.baseURL = resolveApiBaseUrl()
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
        `${resolveApiBaseUrl()}/auth/refresh`,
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
      const origin = resolveServerOrigin()
      const hint = origin
        ? `无法连接服务器（${origin}），请确认后端已启动且与手机在同一局域网`
        : '无法连接服务器，请确认后端已启动（localhost:8080）'
      throw new ApiError('NETWORK', hint)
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
    const message = CODE_MESSAGES[code] ?? body?.message ?? fallback
    throw new ApiError(code, message)
  },
)

/** 统一请求入口：解开 {code,data} 包封，只返回 data */
export async function api<T>(config: AxiosRequestConfig): Promise<T> {
  const response = await http.request<ApiEnvelope<T>>(config)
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
  const message = error instanceof ApiError ? error.message : '操作失败，请稍后重试'
  httpConfig.onNotifyError?.(message, error)
}
