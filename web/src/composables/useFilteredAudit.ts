import { computed, ref } from 'vue'
import { listAudit } from '@/api/account'
import { notifyError } from '@/api/http'
import type { AuditItem } from '@/types/api'

const PAGE_BATCH_SIZE = 50
const MAX_PREFETCH_PAGES = 5

/**
 * 游标分页读取审计日志并按动作类型筛选。
 * 由于后端 /audit 接口按全量记录游标分页，若首页匹配项不足且仍有游标，
 * 会自动向后翻页最多 MAX_PREFETCH_PAGES 次，确保权限记录与设备记录首屏即可见。
 */
export function useFilteredAudit(baseActions: string[], targetMinCount = 10) {
  const rawItems = ref<AuditItem[]>([])
  const cursor = ref<string | null>(null)
  const loading = ref(true)
  const loadingMore = ref(false)
  const activeActions = ref<string[]>(baseActions)

  const baseSet = new Set(baseActions)

  const items = computed(() => {
    const allowed = new Set(activeActions.value)
    return rawItems.value.filter((item) => allowed.has(item.action))
  })

  function setActionFilter(actions: string[]) {
    activeActions.value = actions
    if (items.value.length < targetMinCount && cursor.value && !loading.value && !loadingMore.value) {
      void load(false)
    }
  }

  async function load(reset = false) {
    if (reset) {
      rawItems.value = []
      cursor.value = null
      loading.value = true
    } else {
      loadingMore.value = true
    }

    try {
      const targetCount = reset ? targetMinCount : items.value.length + targetMinCount
      let loops = 0
      do {
        const page = await listAudit(cursor.value ?? undefined, PAGE_BATCH_SIZE)
        const matched = page.items.filter((item) => baseSet.has(item.action))
        rawItems.value = [...rawItems.value, ...matched]
        cursor.value = page.nextCursor
        loops += 1
      } while (
        cursor.value !== null &&
        items.value.length < targetCount &&
        loops < MAX_PREFETCH_PAGES
      )
    } catch (error) {
      notifyError(error)
    } finally {
      loading.value = false
      loadingMore.value = false
    }
  }

  return {
    items,
    cursor,
    loading,
    loadingMore,
    load,
    setActionFilter,
  }
}
