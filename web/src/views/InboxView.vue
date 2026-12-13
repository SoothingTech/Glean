<script setup lang="ts">
import { computed, h, onBeforeUnmount, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { cancelTask, confirmTask, fetchInbox, patchTask, undoTask } from '@/api/views'
import {
  batchOptimizeTasks,
  batchTasks,
  exportTasksCsv,
  optimizeTask,
  restoreTaskOriginal,
} from '@/api/tasks'
import { fetchLlmConfig } from '@/api/llm'
import { ApiError, notifyError } from '@/api/http'
import type { InboxItem, LlmConfigView, SuggestedSlot, TaskPatchBody } from '@/types/api'
import { useClientConfigStore } from '@/stores/clientConfig'
import AutoScheduleRuleChip from '@/components/inbox/AutoScheduleRuleChip.vue'
import InboxToolbar, { type InboxFilter } from '@/components/inbox/InboxToolbar.vue'
import InboxCard from '@/components/inbox/InboxCard.vue'
import InboxHistoryDrawer from '@/components/inbox/InboxHistoryDrawer.vue'
import UndoToast, { type UndoToastState } from '@/components/inbox/UndoToast.vue'

const router = useRouter()
const clientConfig = useClientConfigStore()

const items = ref<InboxItem[]>([])
const loading = ref(false)
const filter = ref<InboxFilter>('all')
const exporting = ref(false)
/** 卡片级并发操作状态：确保单张卡片操作/优化绝不阻塞其他卡片 */
const busyIds = ref<Set<string>>(new Set())
const optimizingIds = ref<Set<string>>(new Set())
const restoringIds = ref<Set<string>>(new Set())
const expandedIds = ref<string[]>([])
const historyOpen = ref(false)

/** 本地大模型配置缓存（用于前端即时校验是否已启用且配置 API Key） */
const llmConfig = ref<LlmConfigView | null>(null)

/** 批量操作：默认隐藏操作栏，勾选至少一条或开启批量管理时再展示 */
const batchMode = ref(false)
const selected = ref<string[]>([])
const batchBusy = ref<'CONFIRM' | 'CANCEL' | 'OPTIMIZE' | null>(null)
const batchLimit = computed(() => clientConfig.limit('batchMaxItems', 50))
const allSelected = computed(
  () => items.value.length > 0 && items.value.every((item) => selected.value.includes(item.taskId)),
)
const optimizableSelectedIds = computed(() => {
  const byId = new Map(items.value.map((it) => [it.taskId, it]))
  return selected.value.filter((id) => {
    const it = byId.get(id)
    if (!it) return false
    const status = optimizingIds.value.has(id) ? 'PENDING' : (it.aiOptimizeStatus ?? 'NONE')
    return status === 'NONE' || status === 'FAILED'
  })
})

/** 存在 PENDING 卡片时的 2.5s 静默轮询定时器 */
let pollTimer: ReturnType<typeof setTimeout> | null = null
let silentPolling = false

/** 5 秒撤销提示条 */
const undoToast = ref<UndoToastState | null>(null)
let undoTimer: ReturnType<typeof setTimeout> | null = null

const summary = computed(() => {
  const pending = items.value.filter((item) => item.status === 'PENDING_CONFIRM').length
  if (items.value.length === 0) return '当前无待拍板事项'
  return `${items.value.length} 条待办 · ${pending} 条待确认`
})

function clearUndoTimer() {
  if (undoTimer) {
    clearTimeout(undoTimer)
    undoTimer = null
  }
}

function showUndoToast(taskId: string, message: string) {
  clearUndoTimer()
  undoToast.value = { taskId, message, undoing: false }
  undoTimer = setTimeout(() => {
    undoToast.value = null
    undoTimer = null
  }, 5000)
}

function dismissUndoToast() {
  clearUndoTimer()
  undoToast.value = null
}

function newRequestId(): string {
  const cryptoApi = globalThis.crypto as Crypto | undefined
  if (cryptoApi && typeof cryptoApi.randomUUID === 'function') {
    return cryptoApi.randomUUID()
  }
  return `k-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 10)}`
}

function isLocalLlmEndpoint(cfg: LlmConfigView): boolean {
  if (cfg.provider?.toLowerCase() === 'ollama') return true
  if (!cfg.baseUrl) return false
  try {
    const host = new URL(cfg.baseUrl).hostname.toLowerCase()
    return host === 'localhost' || host === '127.0.0.1' || host === '::1' || host === '[::1]'
  } catch {
    return false
  }
}

const llmReadyForOptimize = computed(() => {
  const cfg = llmConfig.value
  if (!cfg) return true // 尚未加载完成时交给后端最终校验，避免误拦截
  return Boolean(cfg.enabled && cfg.baseUrl?.trim() && cfg.model?.trim() && (cfg.hasApiKey || isLocalLlmEndpoint(cfg)))
})

function addFlag(target: { value: Set<string> }, id: string) {
  const next = new Set(target.value)
  next.add(id)
  target.value = next
}

function removeFlag(target: { value: Set<string> }, id: string) {
  if (!target.value.has(id)) return
  const next = new Set(target.value)
  next.delete(id)
  target.value = next
}

function stopPollTimer() {
  if (pollTimer) {
    clearTimeout(pollTimer)
    pollTimer = null
  }
}

function schedulePollIfNeeded() {
  stopPollTimer()
  const hasPending =
    optimizingIds.value.size > 0 ||
    items.value.some((item) => item.aiOptimizeStatus === 'PENDING')
  if (!hasPending) return
  pollTimer = setTimeout(() => {
    void pollPendingSilently()
  }, 2500)
}

async function pollPendingSilently() {
  if (silentPolling) return
  silentPolling = true
  try {
    const shell = await fetchInbox(filter.value === 'all' ? undefined : filter.value)
    items.value = shell.items
    const visibleIds = new Set(shell.items.map((item) => item.taskId))
    selected.value = selected.value.filter((id) => visibleIds.has(id))
    expandedIds.value = expandedIds.value.filter((id) => visibleIds.has(id))
    // 后端已明确进入 DONE / FAILED / 离开列表的条目，清掉前端乐观标记
    const nextOpt = new Set(optimizingIds.value)
    for (const id of nextOpt) {
      const current = shell.items.find((it) => it.taskId === id)
      if (!current || current.aiOptimizeStatus !== 'PENDING') {
        nextOpt.delete(id)
      }
    }
    optimizingIds.value = nextOpt
  } catch {
    // 静默轮询不打断用户当前操作
  } finally {
    silentPolling = false
    schedulePollIfNeeded()
  }
}

async function loadLlmStatus() {
  try {
    llmConfig.value = await fetchLlmConfig()
  } catch {
    // 读取失败时保留后端兜底校验
  }
}

function promptLlmConfig() {
  ElMessage({
    type: 'warning',
    duration: 5000,
    showClose: true,
    message: h('span', { style: 'display: inline-flex; align-items: center; gap: 8px; flex-wrap: wrap;' }, [
      h('span', '尚未启用大模型或未配置 API Key，请前往「权限控制 → 大模型管理」配置'),
      h(
        'a',
        {
          href: '/consent#llm-config',
          style: 'color: var(--pine, #1b6b5a); font-weight: 600; text-decoration: underline; cursor: pointer;',
          onClick: (e: MouseEvent) => {
            e.preventDefault()
            ElMessage.closeAll()
            void router.push({ name: 'consent', hash: '#llm-config' })
          },
        },
        '去配置 →',
      ),
    ]),
  })
}

async function load() {
  loading.value = true
  try {
    const shell = await fetchInbox(filter.value === 'all' ? undefined : filter.value)
    items.value = shell.items
    const visibleIds = new Set(shell.items.map((item) => item.taskId))
    selected.value = selected.value.filter((id) => visibleIds.has(id))
    expandedIds.value = expandedIds.value.filter((id) => visibleIds.has(id))
    const nextOpt = new Set(optimizingIds.value)
    for (const id of nextOpt) {
      const current = shell.items.find((it) => it.taskId === id)
      if (!current || current.aiOptimizeStatus !== 'PENDING') {
        nextOpt.delete(id)
      }
    }
    optimizingIds.value = nextOpt
  } catch (error) {
    notifyError(error)
  } finally {
    loading.value = false
    schedulePollIfNeeded()
  }
}

function onFilterChange(next: InboxFilter) {
  filter.value = next
  void load()
}

function toggleExpand(taskId: string) {
  const idx = expandedIds.value.indexOf(taskId)
  if (idx >= 0) expandedIds.value.splice(idx, 1)
  else expandedIds.value.push(taskId)
}

function toggleSelect(taskId: string) {
  const idx = selected.value.indexOf(taskId)
  if (idx >= 0) selected.value.splice(idx, 1)
  else selected.value.push(taskId)
}

function toggleAll() {
  selected.value = allSelected.value ? [] : items.value.map((item) => item.taskId)
}

function clearSelection() {
  selected.value = []
}

async function handlePatch(item: InboxItem, body: TaskPatchBody) {
  addFlag(busyIds, item.taskId)
  try {
    await patchTask(item.taskId, body, item.version)
    ElMessage.success('已保存')
    await load()
  } catch (error) {
    notifyError(error)
  } finally {
    removeFlag(busyIds, item.taskId)
  }
}

async function handleConfirm(item: InboxItem) {
  addFlag(busyIds, item.taskId)
  try {
    await confirmTask(item.taskId, item.version)
    await load()
    showUndoToast(item.taskId, '已确认')
  } catch (error) {
    notifyError(error)
  } finally {
    removeFlag(busyIds, item.taskId)
  }
}

async function handleIgnore(item: InboxItem) {
  addFlag(busyIds, item.taskId)
  try {
    await cancelTask(item.taskId, item.version)
    await load()
    showUndoToast(item.taskId, '已忽略')
  } catch (error) {
    notifyError(error)
  } finally {
    removeFlag(busyIds, item.taskId)
  }
}

/** 冲突顺延建议：仅调用 PATCH 更新待办时间并刷新冲突状态，不自动确认入程 */
async function handleApplySlot(item: InboxItem, slot: SuggestedSlot) {
  addFlag(busyIds, item.taskId)
  try {
    await patchTask(
      item.taskId,
      {
        windowStart: slot.start,
        windowEnd: slot.end,
        clear: ['deadline'],
      },
      item.version,
    )
    ElMessage.success(`已改至 ${slot.label}`)
    await load()
  } catch (error) {
    notifyError(error)
  } finally {
    removeFlag(busyIds, item.taskId)
  }
}

/** 单条手动触发 AI 优化（异步秒返 PENDING + 2.5s 静默轮询，绝不阻塞其他卡片） */
async function handleAiOptimize(item: InboxItem) {
  if (optimizingIds.value.has(item.taskId) || item.aiOptimizeStatus === 'PENDING') return
  if (!llmReadyForOptimize.value) {
    promptLlmConfig()
    return
  }
  addFlag(optimizingIds, item.taskId)
  try {
    const res = await optimizeTask(item.taskId, item.version)
    const idx = items.value.findIndex((it) => it.taskId === item.taskId)
    if (idx >= 0) {
      items.value[idx] = {
        ...items.value[idx],
        aiOptimizeStatus: res.aiOptimizeStatus,
        aiOptimizeReason: res.aiOptimizeReason,
      }
    }
    if (res.alreadyOptimized) {
      removeFlag(optimizingIds, item.taskId)
      ElMessage.info('该待办已完成 AI 优化')
    } else {
      schedulePollIfNeeded()
    }
  } catch (error) {
    removeFlag(optimizingIds, item.taskId)
    if (error instanceof ApiError && error.code === 'E2007') {
      void loadLlmStatus()
      promptLlmConfig()
    } else {
      notifyError(error)
    }
  }
}

/** 一键还原原文：从 raw_snapshot 恢复规则抽取字段 */
async function handleAiRestore(item: InboxItem) {
  if (restoringIds.value.has(item.taskId)) return
  addFlag(restoringIds, item.taskId)
  try {
    await restoreTaskOriginal(item.taskId, item.version)
    ElMessage.success('已还原为规则抽取原文')
    await load()
  } catch (error) {
    notifyError(error)
  } finally {
    removeFlag(restoringIds, item.taskId)
  }
}

/** 批量手动触发 AI 优化：仅提交未优化/失败条目，自动跳过已优化 */
async function handleBatchAiOptimize() {
  if (batchBusy.value) return
  const targets = [...optimizableSelectedIds.value]
  if (targets.length === 0) {
    ElMessage.info('勾选的待办均已优化或正在优化中')
    return
  }
  if (targets.length > batchLimit.value) {
    ElMessage.warning(`一次最多操作 ${batchLimit.value} 条`)
    return
  }
  if (!llmReadyForOptimize.value) {
    promptLlmConfig()
    return
  }
  batchBusy.value = 'OPTIMIZE'
  try {
    const res = await batchOptimizeTasks(targets)
    const acceptedSet = new Set(
      res.results.filter((r) => r.ok && r.aiOptimizeStatus === 'PENDING' && !r.code).map((r) => r.taskId),
    )
    items.value = items.value.map((item) =>
      acceptedSet.has(item.taskId)
        ? { ...item, aiOptimizeStatus: 'PENDING', aiOptimizeReason: null }
        : item,
    )
    for (const id of acceptedSet) {
      addFlag(optimizingIds, id)
    }
    if (res.acceptedCount > 0) {
      const skippedPart = res.skippedCount > 0 ? `，自动跳过 ${res.skippedCount} 条` : ''
      ElMessage.success(`已提交 ${res.acceptedCount} 条待办进行 AI 优化${skippedPart}`)
    } else if (res.skippedCount > 0) {
      ElMessage.info(`所选 ${res.skippedCount} 条均已优化或正在优化中`)
    } else if (res.failedCount > 0) {
      ElMessage.warning(`有 ${res.failedCount} 条提交失败`)
    }
    selected.value = []
    batchMode.value = false
    schedulePollIfNeeded()
  } catch (error) {
    if (error instanceof ApiError && error.code === 'E2007') {
      void loadLlmStatus()
      promptLlmConfig()
    } else {
      notifyError(error)
    }
  } finally {
    batchBusy.value = null
  }
}

async function handleUndo(taskId: string) {
  if (!undoToast.value || undoToast.value.undoing) return
  clearUndoTimer()
  undoToast.value.undoing = true
  try {
    await undoTask(taskId)
    undoToast.value = null
    ElMessage.success('已撤销，事项已回到收件箱')
    await load()
  } catch (error) {
    undoToast.value = null
    notifyError(error)
  }
}

async function runBatch(action: 'CONFIRM' | 'CANCEL') {
  if (batchBusy.value) return
  if (selected.value.length === 0) {
    ElMessage.warning('先勾选任务')
    return
  }
  if (selected.value.length > batchLimit.value) {
    ElMessage.warning(`一次最多 ${batchLimit.value} 条`)
    return
  }
  batchBusy.value = action
  try {
    const res = await batchTasks(action, [...selected.value], newRequestId())
    const label = action === 'CONFIRM' ? '确认入程' : '忽略'
    if (res.failedCount === 0) {
      ElMessage.success(`已${label} ${res.successCount} 条`)
    } else {
      const firstFail = res.results.find((item) => !item.ok)
      ElMessage.warning(
        `已${label} ${res.successCount} 条，${res.failedCount} 条失败` +
          (firstFail?.code ? `（${firstFail.code}）` : ''),
      )
    }
    selected.value = []
    batchMode.value = false
    await load()
  } catch (error) {
    notifyError(error)
  } finally {
    batchBusy.value = null
  }
}

async function downloadCsv() {
  exporting.value = true
  try {
    const status = filter.value === 'all' ? undefined : filter.value
    const blob = await exportTasksCsv(status)
    const url = URL.createObjectURL(blob)
    const link = document.createElement('a')
    link.href = url
    link.download = 'tasks.csv'
    document.body.appendChild(link)
    link.click()
    document.body.removeChild(link)
    URL.revokeObjectURL(url)
    ElMessage.success('已导出 tasks.csv')
  } catch (error) {
    notifyError(error)
  } finally {
    exporting.value = false
  }
}

function goIngest() {
  void router.push({ name: 'ingest' })
}

onMounted(() => {
  void Promise.all([load(), loadLlmStatus()])
})
onBeforeUnmount(() => {
  clearUndoTimer()
  stopPollTimer()
})
</script>

<template>
  <section>
    <header class="page-head">
      <div>
        <h1 class="page-head__title">待办信箱</h1>
        <p class="page-head__sub">AI 自动入程与人工确认之间的缓冲区：需要你拍板的待办会留在这里</p>
      </div>
      <div class="page-head__extra inbox-head-extra">
        <span class="pill pill--brand">
          <span class="pill__dot" />
          {{ summary }}
        </span>
        <AutoScheduleRuleChip />
      </div>
    </header>

    <div class="g-card">
      <InboxToolbar
        :filter="filter"
        :loading="loading"
        :exporting="exporting"
        :can-export="clientConfig.enabled('csvExport')"
        :can-batch="clientConfig.enabled('batchTasks')"
        :batch-mode="batchMode"
        :selected-count="selected.length"
        :optimizable-selected-count="optimizableSelectedIds.length"
        :all-selected="allSelected"
        :batch-limit="batchLimit"
        :batch-busy="batchBusy"
        @update:filter="onFilterChange"
        @update:batch-mode="(v) => (batchMode = v)"
        @refresh="load"
        @open-history="historyOpen = true"
        @export-csv="downloadCsv"
        @toggle-all="toggleAll"
        @batch-confirm="runBatch('CONFIRM')"
        @batch-cancel="runBatch('CANCEL')"
        @batch-ai-optimize="handleBatchAiOptimize"
        @clear-selection="clearSelection"
      />

      <div v-if="!loading && items.length === 0" class="inbox-empty">
        <el-empty :image-size="76" description=" ">
          <template #description>
            <p class="inbox-empty__title">当前没有需要人工拍板的待办</p>
            <p class="inbox-empty__sub">
              要素明确的事项已为你自动安排至日程，当前没有需要人工拍板的待办。
            </p>
          </template>
          <el-button type="primary" plain @click="goIngest">
            去「信息采集」粘贴一条消息试试
          </el-button>
        </el-empty>
      </div>

      <div v-else v-loading="loading" class="inbox-list">
        <InboxCard
          v-for="item in items"
          :key="item.taskId"
          :item="item"
          :expanded="expandedIds.includes(item.taskId)"
          :selected="selected.includes(item.taskId)"
          :can-batch="clientConfig.enabled('batchTasks')"
          :busy="busyIds.has(item.taskId)"
          :optimizing="optimizingIds.has(item.taskId)"
          :restoring="restoringIds.has(item.taskId)"
          @toggle-expand="toggleExpand"
          @toggle-select="toggleSelect"
          @confirm="handleConfirm"
          @ignore="handleIgnore"
          @patch="handlePatch"
          @apply-slot="handleApplySlot"
          @ai-optimize="handleAiOptimize"
          @ai-restore="handleAiRestore"
        />
      </div>
    </div>

    <InboxHistoryDrawer v-model:visible="historyOpen" @changed="load" />
    <UndoToast :state="undoToast" @undo="handleUndo" @dismiss="dismissUndoToast" />
  </section>
</template>

<style scoped>
.inbox-head-extra {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.inbox-list {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.inbox-empty {
  padding: 20px 0 12px;
}

.inbox-empty__title {
  margin: 0;
  font-size: 15px;
  font-weight: 600;
  color: var(--ink, #1e293b);
}

.inbox-empty__sub {
  margin: 6px 0 0;
  font-size: 13px;
  color: var(--muted, #64748b);
  line-height: 1.6;
}
</style>
