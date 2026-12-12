<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { cancelTask, confirmTask, fetchInbox, patchTask, undoTask } from '@/api/views'
import { batchTasks, exportTasksCsv } from '@/api/tasks'
import { notifyError } from '@/api/http'
import type { InboxItem, SuggestedSlot, TaskPatchBody } from '@/types/api'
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
const busyId = ref<string | null>(null)
const expandedIds = ref<string[]>([])
const historyOpen = ref(false)

/** 批量操作：默认隐藏操作栏，勾选至少一条或开启批量管理时再展示 */
const batchMode = ref(false)
const selected = ref<string[]>([])
const batchBusy = ref<'CONFIRM' | 'CANCEL' | null>(null)
const batchLimit = computed(() => clientConfig.limit('batchMaxItems', 50))
const allSelected = computed(
  () => items.value.length > 0 && items.value.every((item) => selected.value.includes(item.taskId)),
)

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

async function load() {
  loading.value = true
  try {
    const shell = await fetchInbox(filter.value === 'all' ? undefined : filter.value)
    items.value = shell.items
    const visibleIds = new Set(shell.items.map((item) => item.taskId))
    selected.value = selected.value.filter((id) => visibleIds.has(id))
    expandedIds.value = expandedIds.value.filter((id) => visibleIds.has(id))
  } catch (error) {
    notifyError(error)
  } finally {
    loading.value = false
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
  busyId.value = item.taskId
  try {
    await patchTask(item.taskId, body, item.version)
    ElMessage.success('已保存')
    await load()
  } catch (error) {
    notifyError(error)
  } finally {
    busyId.value = null
  }
}

async function handleConfirm(item: InboxItem) {
  busyId.value = item.taskId
  try {
    await confirmTask(item.taskId, item.version)
    await load()
    showUndoToast(item.taskId, '已确认')
  } catch (error) {
    notifyError(error)
  } finally {
    busyId.value = null
  }
}

async function handleIgnore(item: InboxItem) {
  busyId.value = item.taskId
  try {
    await cancelTask(item.taskId, item.version)
    await load()
    showUndoToast(item.taskId, '已忽略')
  } catch (error) {
    notifyError(error)
  } finally {
    busyId.value = null
  }
}

/** 冲突顺延建议：仅调用 PATCH 更新待办时间并刷新冲突状态，不自动确认入程 */
async function handleApplySlot(item: InboxItem, slot: SuggestedSlot) {
  busyId.value = item.taskId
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
    busyId.value = null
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
  busyId.value = '__export__'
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
    busyId.value = null
  }
}

function goIngest() {
  void router.push({ name: 'ingest' })
}

onMounted(load)
onBeforeUnmount(clearUndoTimer)
</script>

<template>
  <section>
    <header class="page-head">
      <div>
        <h1 class="page-head__title">待办收件箱</h1>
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
        :exporting="busyId === '__export__'"
        :can-export="clientConfig.enabled('csvExport')"
        :can-batch="clientConfig.enabled('batchTasks')"
        :batch-mode="batchMode"
        :selected-count="selected.length"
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
          :busy="busyId === item.taskId"
          @toggle-expand="toggleExpand"
          @toggle-select="toggleSelect"
          @confirm="handleConfirm"
          @ignore="handleIgnore"
          @patch="handlePatch"
          @apply-slot="handleApplySlot"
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
