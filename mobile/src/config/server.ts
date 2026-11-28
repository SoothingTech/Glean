import { Capacitor } from '@capacitor/core'
import axios from 'axios'
import { ref } from 'vue'

const SERVER_ORIGIN_KEY = 'glean.serverBaseUrl'

function readInitialOrigin(): string {
  const saved = localStorage.getItem(SERVER_ORIGIN_KEY)
  if (saved) {
    try {
      return normalizeServerOrigin(saved)
    } catch {
      localStorage.removeItem(SERVER_ORIGIN_KEY)
    }
  }
  const envOrigin = import.meta.env.VITE_API_ORIGIN?.trim()
  if (envOrigin && Capacitor.isNativePlatform()) {
    try {
      return normalizeServerOrigin(envOrigin)
    } catch {
      return ''
    }
  }
  return ''
}

/** 响应式当前服务器地址（不含 /api/v1），供 UI 与拦截器实时读取 */
export const serverOriginState = ref<string>(readInitialOrigin())

export function normalizeServerOrigin(raw: string): string {
  const trimmed = raw.trim()
  if (!trimmed) return ''

  const withScheme = /^https?:\/\//i.test(trimmed) ? trimmed : `http://${trimmed}`
  const parsed = new URL(withScheme)
  if (!parsed.hostname) {
    throw new Error('请输入有效的 IP 或域名')
  }
  return `${parsed.protocol}//${parsed.host}`
}

export function getServerOrigin(): string {
  const saved = localStorage.getItem(SERVER_ORIGIN_KEY)
  if (saved !== null) {
    try {
      const normalized = normalizeServerOrigin(saved)
      if (serverOriginState.value !== normalized) {
        serverOriginState.value = normalized
      }
      return normalized
    } catch {
      return ''
    }
  }
  return serverOriginState.value
}

export function saveServerOrigin(raw: string): string {
  const normalized = normalizeServerOrigin(raw)
  if (normalized) {
    localStorage.setItem(SERVER_ORIGIN_KEY, normalized)
  } else {
    localStorage.removeItem(SERVER_ORIGIN_KEY)
  }
  serverOriginState.value = normalized
  return normalized
}

export interface HealthProbeResult {
  ok: boolean
  status: string
  url: string
  detail: string
}

/**
 * 探测后端 Spring Boot Actuator 健康状态。
 * 直接访问根路径 /actuator/health，绝不拼接 /api/v1。
 */
export async function testServerHealth(rawCandidate: string): Promise<HealthProbeResult> {
  const origin = normalizeServerOrigin(rawCandidate)
  const healthUrl = origin ? `${origin}/actuator/health` : '/actuator/health'
  try {
    const response = await axios.get<{ status?: string }>(healthUrl, { timeout: 5000 })
    const status = response.data?.status ?? 'UNKNOWN'
    const ok = status === 'UP'
    return {
      ok,
      status,
      url: healthUrl,
      detail: ok ? '连接成功，后端服务状态正常（UP）' : `服务返回状态：${status}`,
    }
  } catch (error) {
    const msg = axios.isAxiosError(error)
      ? error.response
        ? `HTTP ${error.response.status}`
        : '网络不可达或超时（请检查 IP、端口 8080 及 Windows 防火墙）'
      : '探测失败'
    return {
      ok: false,
      status: 'DOWN',
      url: healthUrl,
      detail: msg,
    }
  }
}
