import { defineStore } from 'pinia'
import { ref } from 'vue'
import { fetchAutoSchedule, updateAutoSchedule } from '@/api/account'
import type { AutoScheduleMode } from '@/types/api'

/**
 * 自动入程档位状态（收件箱浮层与权限控制页共用）。
 * 后端落在 consent.scope.autoScheduleMode，默认 BALANCED。
 */
export const useAutoScheduleStore = defineStore('autoSchedule', () => {
  const mode = ref<AutoScheduleMode>('BALANCED')
  const updatedAt = ref<string | null>(null)
  const loaded = ref(false)
  const loading = ref(false)
  const saving = ref(false)

  async function load(force = false) {
    if (loading.value) return
    if (loaded.value && !force) return
    loading.value = true
    try {
      const res = await fetchAutoSchedule()
      mode.value = res.mode
      updatedAt.value = res.updatedAt
      loaded.value = true
    } catch {
      // 读失败保留默认值，不阻塞收件箱渲染
    } finally {
      loading.value = false
    }
  }

  async function setMode(next: AutoScheduleMode) {
    if (saving.value || next === mode.value) return
    const prev = mode.value
    mode.value = next
    saving.value = true
    try {
      const res = await updateAutoSchedule(next)
      mode.value = res.mode
      updatedAt.value = res.updatedAt
      loaded.value = true
    } catch (error) {
      mode.value = prev
      throw error
    } finally {
      saving.value = false
    }
  }

  function syncFromConsent(rawMode?: string | null, at?: string | null) {
    if (rawMode === 'CONSERVATIVE' || rawMode === 'BALANCED' || rawMode === 'AGGRESSIVE') {
      mode.value = rawMode
    } else {
      mode.value = 'BALANCED'
    }
    if (at !== undefined) updatedAt.value = at
    loaded.value = true
  }

  function reset() {
    mode.value = 'BALANCED'
    updatedAt.value = null
    loaded.value = false
  }

  return { mode, updatedAt, loaded, loading, saving, load, setMode, syncFromConsent, reset }
})
