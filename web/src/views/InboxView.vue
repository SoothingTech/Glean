<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { cancelTask, confirmTask, doneTask, fetchInbox, patchTask, undoTask } from '@/api/views'
import { batchTasks, exportTasksCsv } from '@/api/tasks'
import { notifyError } from '@/api/http'
import type { InboxItem, TaskStatus } from '@/types/api'
import { useClientConfigStore } from '@/stores/clientConfig'

const items = ref<InboxItem[]>([])
const clientConfig = useClientConfigStore()
/** 批量操作：勾选的任务 id（与列表同源，刷新后自动剔除已消失的） */
const selected = ref<string[]>([])
const batchBusy = ref<'CONFIRM' | 'CANCEL' | null>(null)
const allSelected = computed(
  () => items.value.length > 0 && items.value.every((item) => selected.value.includes(item.taskId)),
)
/** 上限来自 /config/client（后端 ≤50），提前挡住，避免点下去才 400 */
const batchLimit = computed(() => clientConfig.limit('batchMaxItems', 50))
const batchOverLimit = computed(() => selected.value.length > batchLimit.value)

function toggleOne(item: InboxItem) {
  const index = selected.value.indexOf(item.taskId)
  if (index >= 0) selected.value.splice(index, 1)
  else selected.value.push(item.taskId)
}

function toggleAll() {
  selected.value = allSelected.value ? [] : items.value.map((item) => item.taskId)
}

/** 批量确认/忽略：部分成功也要把失败条数告诉用户，而不是就说"失败" */
/** 非安全上下文（局域网 http）没有 crypto.randomUUID，退回时间戳+随机串 */
function newRequestId(): string {
  const cryptoApi = globalThis.crypto as Crypto | undefined
  if (cryptoApi && typeof cryptoApi.randomUUID === 'function') {
    return cryptoApi.randomUUID()
  }
  return `k-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 10)}`
}

async function runBatch(action: 'CONFIRM' | 'CANCEL') {
  // 一个批量在飞时不允许再发：两个请求会共享 selected，且服务端是逐条执行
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
    const label = action === 'CONFIRM' ? '确认' : '忽略'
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
    await load()
  } catch (error) {
    notifyError(error)
  } finally {
    batchBusy.value = null
  }
}
const loading = ref(false)
const filter = ref<'all' | 'PENDING_CONFIRM' | 'CANDIDATE'>('all')
const editingId = ref<string | null>(null)
const draftTitle = ref('')
const busyId = ref<string | null>(null)

const STATUS_LABEL: Record<TaskStatus, string> = {
  CANDIDATE: '候选',
  PENDING_CONFIRM: '待确认',
  CONFIRMED: '已确认',
  SCHEDULED: '已排程',
  DONE: '已完成',
  CANCELLED: '已取消',
  EXPIRED: '已过期',
}

const summary = computed(() => {
  const pending = items.value.filter((item) => item.status === 'PENDING_CONFIRM').length
  return items.value.length === 0
    ? '收件箱是空的'
    : `${items.value.length} 条待办，${pending} 条等待确认`
})

/** 导出当前用户的任务清单（.csv，Excel 可直接打开） */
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
    ElMessage.success('已导出 .csv')
  } catch (error) {
    notifyError(error)
  } finally {
    busyId.value = null
  }
}

async function load() {
  loading.value = true
  try {
    const shell = await fetchInbox(filter.value === 'all' ? undefined : filter.value)
    items.value = shell.items
    // 勾选项跟着列表走：切换筛选/任务被别处处理掉后不留幽灵勾选
    selected.value = selected.value.filter((id) => shell.items.some((item) => item.taskId === id))
  } catch (error) {
    notifyError(error)
  } finally {
    loading.value = false
  }
}

function formatTime(value: string | null): string {
  if (!value) return ''
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return value
  return new Intl.DateTimeFormat('zh-CN', {
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
  }).format(date)
}

function confidenceText(value: number): string {
  return `置信度 ${Math.round(value * 100)}%`
}

function startEdit(item: InboxItem) {
  editingId.value = item.taskId
  draftTitle.value = item.title
}

function cancelEdit() {
  editingId.value = null
  draftTitle.value = ''
}

async function saveTitle(item: InboxItem) {
  const title = draftTitle.value.trim()
  if (!title) {
    ElMessage.warning('标题不能为空')
    return
  }
  busyId.value = item.taskId
  try {
    await patchTask(item.taskId, { title }, item.version)
    ElMessage.success('已保存')
    cancelEdit()
    await load()
  } catch (error) {
    notifyError(error)
  } finally {
    busyId.value = null
  }
}

async function act(item: InboxItem, action: 'confirm' | 'done' | 'cancel' | 'undo') {
  busyId.value = item.taskId
  try {
    if (action === 'confirm') await confirmTask(item.taskId, item.version)
    else if (action === 'done') await doneTask(item.taskId, item.version)
    else if (action === 'cancel') await cancelTask(item.taskId, item.version)
    else await undoTask(item.taskId)
    ElMessage.success(
      action === 'confirm' ? '已确认' : action === 'done' ? '已完成' : action === 'cancel' ? '已取消' : '已撤销',
    )
    await load()
  } catch (error) {
    notifyError(error)
  } finally {
    busyId.value = null
  }
}

onMounted(load)
</script>

<template>
  <section>
    <header class="page-head">
      <div>
        <h1 class="page-head__title">待办收件箱</h1>
        <p class="page-head__sub">从消息里捡出来的事务都在这里：确认后进入日程，拿不准的先放着</p>
      </div>
      <div class="page-head__extra">
        <span class="pill pill--brand">
          <span class="pill__dot" />
          {{ summary }}
        </span>
      </div>
    </header>

    <div class="g-card">
      <div class="g-card__head" style="margin-bottom: 14px; display: flex; gap: 12px; align-items: center">
        <h2 class="g-card__title">收件箱</h2>
        <el-radio-group v-model="filter" size="small" @change="load">
          <el-radio-button label="all">全部</el-radio-button>
          <el-radio-button label="PENDING_CONFIRM">待确认</el-radio-button>
          <el-radio-button label="CANDIDATE">候选</el-radio-button>
        </el-radio-group>
        <el-button size="small" :loading="loading" @click="load">刷新</el-button>
        <el-button
        v-if="clientConfig.enabled('csvExport')"
        size="small"
        :loading="busyId === '__export__'"
        @click="downloadCsv"
      >导出 CSV</el-button>
        <template v-if="clientConfig.enabled('batchTasks')">
          <el-checkbox :model-value="allSelected" @change="toggleAll">全选</el-checkbox>
          <el-button
            size="small"
            type="primary"
            plain
            :disabled="selected.length === 0 || batchOverLimit"
            :loading="batchBusy === 'CONFIRM'"
            @click="runBatch('CONFIRM')"
          >批量确认（{{ selected.length }} / {{ batchLimit }}）</el-button>
          <el-button
            size="small"
            plain
            :disabled="selected.length === 0 || batchOverLimit"
            :loading="batchBusy === 'CANCEL'"
            @click="runBatch('CANCEL')"
          >批量忽略</el-button>
          <span v-if="batchOverLimit" class="field-hint" style="color: var(--el-color-warning)">
            一次最多 {{ batchLimit }} 条，已选 {{ selected.length }}
          </span>
        </template>
      </div>

      <el-empty v-if="!loading && items.length === 0" description="还没有待办：去「信息采集」粘贴一条消息试试" />

      <div v-loading="loading" class="inbox">
        <article v-for="item in items" :key="item.taskId" class="inbox__item">
          <div class="inbox__main">
            <div class="inbox__title-row">
              <el-checkbox
                v-if="clientConfig.enabled('batchTasks')"
                :model-value="selected.includes(item.taskId)"
                @change="toggleOne(item)"
              />
              <template v-if="editingId === item.taskId">
                <el-input v-model="draftTitle" size="small" maxlength="60" style="max-width: 360px" />
                <el-button size="small" type="primary" :loading="busyId === item.taskId" @click="saveTitle(item)">
                  保存
                </el-button>
                <el-button size="small" @click="cancelEdit">取消</el-button>
              </template>
              <template v-else>
                <RouterLink :to="`/tasks/${item.taskId}`" class="inbox__title inbox__title--link">
                  {{ item.title }}
                </RouterLink>
                <el-button size="small" text @click="startEdit(item)">编辑</el-button>
              </template>
            </div>

            <div class="inbox__meta">
              <span class="pill">{{ STATUS_LABEL[item.status] ?? item.status }}</span>
              <span v-if="item.type" class="mono">{{ item.type }}</span>
              <span v-if="item.deadline" class="mono">截止 {{ formatTime(item.deadline) }}</span>
              <span v-else-if="item.windowEnd" class="mono">结束 {{ formatTime(item.windowEnd) }}</span>
              <span class="mono">{{ confidenceText(item.confidence) }}</span>
            </div>

            <blockquote v-if="item.sourceText" class="inbox__source">
              {{ item.sourceText }}
            </blockquote>
          </div>

          <div class="inbox__actions">
            <el-button
              v-if="item.status === 'CANDIDATE' || item.status === 'PENDING_CONFIRM'"
              size="small"
              type="primary"
              :loading="busyId === item.taskId"
              @click="act(item, 'confirm')"
            >
              确认
            </el-button>
            <el-button
              v-if="item.status === 'CONFIRMED' || item.status === 'SCHEDULED'"
              size="small"
              type="success"
              :loading="busyId === item.taskId"
              @click="act(item, 'done')"
            >
              完成
            </el-button>
            <el-button
              v-if="!['DONE', 'CANCELLED', 'EXPIRED'].includes(item.status)"
              size="small"
              :loading="busyId === item.taskId"
              @click="act(item, 'cancel')"
            >
              取消
            </el-button>
            <el-button size="small" text :loading="busyId === item.taskId" @click="act(item, 'undo')">
              撤销
            </el-button>
          </div>
        </article>
      </div>
    </div>
  </section>
</template>

<style scoped>
.inbox {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.inbox__item {
  display: flex;
  justify-content: space-between;
  gap: 16px;
  padding: 14px 16px;
  border: 1px solid var(--g-line, #e5e7eb);
  border-radius: 12px;
}

.inbox__title-row {
  display: flex;
  align-items: center;
  gap: 8px;
}

.inbox__title {
  margin: 0;
  font-size: 15px;
  font-weight: 600;
}

.inbox__title--link {
  color: inherit;
  text-decoration: none;
}

.inbox__title--link:hover {
  text-decoration: underline;
}

.inbox__meta {
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
  margin-top: 6px;
  font-size: 12px;
  color: var(--g-muted, #6b7280);
}

.inbox__source {
  margin: 10px 0 0;
  padding-left: 10px;
  border-left: 2px solid var(--g-line, #e5e7eb);
  font-size: 12px;
  color: var(--g-muted, #6b7280);
}

.inbox__actions {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
}
</style>