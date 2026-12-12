<script setup lang="ts">
import { ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { cancelTask, fetchInboxHistory, reopenTask } from '@/api/views'
import { notifyError } from '@/api/http'
import type { InboxHistoryItem } from '@/types/api'
import { formatShortTime, formatTimeSummary, TASK_STATUS_LABELS, taskTypeLabel } from '@/utils/inboxLabels'

const props = defineProps<{
  visible: boolean
}>()

const emit = defineEmits<{
  'update:visible': [value: boolean]
  changed: []
}>()

const tab = ref<'AUTO' | 'HANDLED'>('AUTO')
const loading = ref(false)
const busyId = ref<string | null>(null)
const items = ref<InboxHistoryItem[]>([])

async function load() {
  loading.value = true
  try {
    const shell = await fetchInboxHistory(tab.value, 7, 50)
    items.value = shell.items
  } catch (error) {
    notifyError(error)
  } finally {
    loading.value = false
  }
}

watch(
  () => props.visible,
  (open) => {
    if (open) void load()
  },
)

function onTabChange(next: string | number | boolean | undefined) {
  if (next === 'AUTO' || next === 'HANDLED') {
    tab.value = next
    void load()
  }
}

function actionLabel(item: InboxHistoryItem): string {
  if (item.historyKind === 'AUTO') return '自动入程'
  if (item.action === 'CONFIRMED') return '已确认'
  if (item.action === 'CANCELLED') return '已忽略'
  return item.currentStatusLabel || TASK_STATUS_LABELS[item.currentStatus] || item.action
}

async function handleReopen(item: InboxHistoryItem) {
  busyId.value = item.taskId
  try {
    await reopenTask(item.taskId, item.version)
    ElMessage.success(
      item.currentStatus === 'CANCELLED' ? '已恢复到待办收件箱' : '已撤回至待办收件箱',
    )
    await load()
    emit('changed')
  } catch (error) {
    notifyError(error)
  } finally {
    busyId.value = null
  }
}

async function handleRemoveFromPlan(item: InboxHistoryItem) {
  busyId.value = item.taskId
  try {
    await cancelTask(item.taskId, item.version)
    ElMessage.success('已从日程移除')
    await load()
    emit('changed')
  } catch (error) {
    notifyError(error)
  } finally {
    busyId.value = null
  }
}
</script>

<template>
  <el-drawer
    :model-value="visible"
    title="收件箱历史记录"
    size="460px"
    destroy-on-close
    @update:model-value="(v) => emit('update:visible', Boolean(v))"
  >
    <div class="hist">
      <div class="hist__head">
        <el-radio-group :model-value="tab" size="small" @change="onTabChange">
          <el-radio-button label="AUTO">最近自动入程</el-radio-button>
          <el-radio-button label="HANDLED">已处理（7天内）</el-radio-button>
        </el-radio-group>
        <el-button size="small" :loading="loading" @click="load">刷新</el-button>
      </div>

      <p class="hist__desc">
        <template v-if="tab === 'AUTO'">
          展示近 7 天内由 AI 自动写入日程的事项，可随时撤回至收件箱或直接移除。
        </template>
        <template v-else>
          展示近 7 天内你已确认或已忽略的事项，误点忽略可一键恢复到收件箱。
        </template>
      </p>

      <div v-loading="loading" class="hist__list">
        <el-empty
          v-if="!loading && items.length === 0"
          :image-size="64"
          :description="tab === 'AUTO' ? '近 7 天暂无自动入程记录' : '近 7 天暂无已处理记录'"
        />

        <article v-for="item in items" :key="`${item.taskId}-${item.actionAt}`" class="hcard">
          <div class="hcard__top">
            <h4 class="hcard__title">{{ item.title }}</h4>
            <span
              class="hcard__badge"
              :class="item.currentStatus === 'CANCELLED' ? 'hcard__badge--muted' : 'hcard__badge--brand'"
            >
              {{ actionLabel(item) }}
            </span>
          </div>

          <div class="hcard__meta">
            <span>{{ taskTypeLabel(item) }}</span>
            <span v-if="formatTimeSummary(item)" class="mono">{{ formatTimeSummary(item) }}</span>
            <span class="hcard__time">操作于 {{ formatShortTime(item.actionAt) }}</span>
          </div>

          <p v-if="item.sourceText" class="hcard__quote">{{ item.sourceText }}</p>

          <div class="hcard__foot">
            <span class="hcard__status">当前状态：{{ item.currentStatusLabel }}</span>
            <div class="hcard__actions">
              <template v-if="tab === 'AUTO'">
                <el-button
                  v-if="item.canReopen"
                  size="small"
                  type="primary"
                  plain
                  :loading="busyId === item.taskId"
                  @click="handleReopen(item)"
                >
                  撤回至收件箱
                </el-button>
                <el-button
                  v-if="item.canRemoveFromPlan"
                  size="small"
                  :loading="busyId === item.taskId"
                  @click="handleRemoveFromPlan(item)"
                >
                  从日程移除
                </el-button>
              </template>
              <template v-else>
                <el-button
                  v-if="item.canReopen"
                  size="small"
                  type="primary"
                  plain
                  :loading="busyId === item.taskId"
                  @click="handleReopen(item)"
                >
                  {{ item.currentStatus === 'CANCELLED' ? '恢复到收件箱' : '撤回至收件箱' }}
                </el-button>
              </template>
            </div>
          </div>
        </article>
      </div>
    </div>
  </el-drawer>
</template>

<style scoped>
.hist {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.hist__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.hist__desc {
  margin: 0;
  font-size: 12.5px;
  color: var(--muted, #64748b);
  line-height: 1.55;
}

.hist__list {
  display: flex;
  flex-direction: column;
  gap: 10px;
  min-height: 120px;
}

.hcard {
  padding: 12px 14px;
  border-radius: 12px;
  border: 1px solid var(--line, #e6ecea);
  background: var(--paper, #ffffff);
  display: flex;
  flex-direction: column;
  gap: 7px;
}

.hcard__top {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 8px;
}

.hcard__title {
  margin: 0;
  font-size: 14px;
  font-weight: 600;
  color: var(--ink, #1e293b);
  line-height: 1.4;
}

.hcard__badge {
  flex-shrink: 0;
  font-size: 11px;
  font-weight: 500;
  padding: 2px 8px;
  border-radius: 999px;
}

.hcard__badge--brand {
  background: var(--pine-soft, #edf6f3);
  color: var(--pine-deep, #145346);
}

.hcard__badge--muted {
  background: var(--neutral-soft, #f1f5f9);
  color: var(--muted, #64748b);
}

.hcard__meta {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  font-size: 12px;
  color: var(--muted, #64748b);
}

.hcard__time {
  margin-left: auto;
}

.hcard__quote {
  margin: 0;
  padding: 6px 10px;
  border-left: 2px solid var(--pine-border, #cbe5dc);
  border-radius: 0 6px 6px 0;
  background: var(--surface, #f8fafb);
  font-size: 12px;
  color: var(--ink-soft, #475569);
  line-height: 1.5;
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
}

.hcard__foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding-top: 6px;
  border-top: 1px dashed #eef3f1;
}

.hcard__status {
  font-size: 12px;
  color: var(--subtle, #94a3b8);
}

.hcard__actions {
  display: flex;
  align-items: center;
  gap: 6px;
}
</style>
