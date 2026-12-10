import { defineStore } from 'pinia'
import { ref } from 'vue'
import { fetchClientConfig, type ClientConfig } from '@/api/config'

const CACHE_KEY = 'glean.clientConfig'

/** 从 localStorage 读缓存（按 version 判断是否仍有效） */
function readCache(): ClientConfig | null {
  try {
    const raw = localStorage.getItem(CACHE_KEY)
    return raw ? (JSON.parse(raw) as ClientConfig) : null
  } catch {
    return null
  }
}

function writeCache(config: ClientConfig) {
  try {
    localStorage.setItem(CACHE_KEY, JSON.stringify(config))
  } catch {
    // 隐私模式/配额满：缓存失败不影响功能
  }
}

export const useClientConfigStore = defineStore('clientConfig', () => {
  const config = ref<ClientConfig | null>(readCache())
  const loading = ref(false)

  /**
   * 特性开关。只做「关闭」：没声明或读取失败一律视为可用，
   * 避免配置接口抖动把导出/批量这些入口藏掉。
   */
  function enabled(feature: string): boolean {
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

  return { config, loading, enabled, limit, load }
})
