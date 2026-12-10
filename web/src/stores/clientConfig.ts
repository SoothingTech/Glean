import { defineStore } from 'pinia'
import { ref } from 'vue'
import { fetchClientConfig, type ClientConfig } from '@/api/config'

const CACHE_KEY = 'glean.clientConfig'
/** 缓存超过这个时长就当过期：配置可能已在后端改过，下次启动重新拉 */
const CACHE_TTL_MS = 24 * 60 * 60 * 1000

interface CachedConfig {
  savedAt: number
  config: ClientConfig
}

/** 形状校验：localStorage 是外部输入，坏数据不能让页面炸 */
function isValidConfig(value: unknown): value is ClientConfig {
  if (!value || typeof value !== 'object') return false
  const candidate = value as Partial<ClientConfig>
  return (
    typeof candidate.version === 'string' &&
    candidate.version.length > 0 &&
    !!candidate.features &&
    typeof candidate.features === 'object'
  )
}

function readCache(): ClientConfig | null {
  try {
    const raw = localStorage.getItem(CACHE_KEY)
    if (!raw) return null
    const parsed = JSON.parse(raw) as CachedConfig
    if (!parsed || typeof parsed.savedAt !== 'number') return null
    if (Date.now() - parsed.savedAt > CACHE_TTL_MS) {
      localStorage.removeItem(CACHE_KEY)
      return null
    }
    return isValidConfig(parsed.config) ? parsed.config : null
  } catch {
    return null
  }
}

function writeCache(config: ClientConfig) {
  try {
    const payload: CachedConfig = { savedAt: Date.now(), config }
    localStorage.setItem(CACHE_KEY, JSON.stringify(payload))
  } catch {
    // 隐私模式/配额满：缓存失败不影响功能
  }
}

/** 特性名集中在这里：拼错会在编译期报错，而不是静默变成"未声明即可用" */
export const CLIENT_FEATURES = [
  'batchTasks',
  'taskRevisions',
  'csvExport',
  'icsExport',
  'syncChanges',
  'calendarView',
  'llmExtraction',
] as const
export type ClientFeature = (typeof CLIENT_FEATURES)[number]

export const useClientConfigStore = defineStore('clientConfig', () => {
  const config = ref<ClientConfig | null>(readCache())
  const loading = ref(false)

  /**
   * 特性开关。只做「关闭」：没声明或读取失败一律视为可用，
   * 避免配置接口抖动把导出/批量这些入口藏掉。
   */
  function enabled(feature: ClientFeature): boolean {
    return config.value?.features?.[feature] !== false
  }

  function limit(name: string, fallback: number): number {
    const value = config.value?.limits?.[name]
    return typeof value === 'number' ? value : fallback
  }

  async function load(force = false) {
    if (loading.value) return
    // 有缓存且不强制刷新时先用缓存，后台再按需刷新（版本不变则无需替换）
    loading.value = true
    try {
      const fresh = await fetchClientConfig()
      if (!isValidConfig(fresh)) return
      if (force || fresh.version !== config.value?.version) {
        config.value = fresh
        writeCache(fresh)
      }
    } catch {
      // 配置拉取失败保持旧值/默认值，不打扰用户
    } finally {
      loading.value = false
    }
  }

  /** 登出时清掉：配置里虽无用户数据，但避免换账号后沿用旧开关 */
  function reset() {
    config.value = null
    try {
      localStorage.removeItem(CACHE_KEY)
    } catch {
      // 忽略
    }
  }

  return { config, loading, enabled, limit, load, reset }
})
