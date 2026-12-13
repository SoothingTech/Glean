<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRoute } from 'vue-router'
import { getRevisions, getTask } from '@/api/tasks'
import { notifyError } from '@/api/http'
import type { TaskDetailFull, TaskEvidence, TaskRevisionItem } from '@/types/api'

const route = useRoute()
const task = ref<TaskDetailFull | null>(null)
const loading = ref(false)
const error = ref<string | null>(null)
const revisions = ref<TaskRevisionItem[]>([])
const revisionUnavailable = ref(false)

const PART_LABEL: Record<string, string> = {
  c_time: '时间',
  c_place: '地点',
  c_type: '类型',
  c_title: '标题',
}

const taskId = computed(() => String(route.params.id ?? ''))

async function load() {
  if (!taskId.value) return
  loading.value = true
  error.value = null
  try {
    task.value = await getTask(taskId.value)
  } catch (e) {
    error.value = '任务不存在，或已被删除'
    notifyError(e)
  } finally {
    loading.value = false
  }
  await loadRevisions()
}

/** 修订历史是可选增强：接口未上线（或 404）时静默隐藏，不影响详情页 */
async function loadRevisions() {
  revisionUnavailable.value = false
  try {
    revisions.value = await getRevisions(taskId.value)
  } catch {
    revisionUnavailable.value = true
    revisions.value = []
  }
}

const ACTION_LABEL: Record<string, string> = {
  CREATED: '创建',
  UPDATED: '编辑',
  CONFIRMED: '确认',
  DONE: '完成',
  CANCELLED: '取消',
  UNDONE: '撤销',
  REOPENED: '撤回/恢复',
  SCHEDULED: '排程',
  AI_OPTIMIZED: 'AI 优化',
  AI_RESTORED: '还原原文',
}

function actionLabel(action: string): string {
  return ACTION_LABEL[action] ?? action
}

/** 把 before/after 之间真正变化的字段挑出来展示 */
function changedFields(revision: TaskRevisionItem): string {
  const keys = new Set([...Object.keys(revision.before ?? {}), ...Object.keys(revision.after ?? {})])
  const changed: string[] = []
  keys.forEach((key) => {
    const before = JSON.stringify((revision.before ?? {})[key] ?? null)
    const after = JSON.stringify((revision.after ?? {})[key] ?? null)
    if (before !== after) changed.push(key)
  })
  return changed.join('、')
}

function formatTime(value: string | null): string {
  if (!value) return '—'
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return value
  return new Intl.DateTimeFormat('zh-CN', {
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
  }).format(date)
}

function spanEntries(evidence: TaskEvidence | undefined) {
  if (!evidence) return []
  return (['type', 'title', 'time', 'place'] as const)
    .map((field) => ({ field, span: evidence[field] }))
    .filter((row): row is { field: string; span: { span: [number, number]; text: string } } => Boolean(row.span))
}

/** 把原文按证据区间切段（span 以码位计，用 Array.from 避免代理对错位） */
const sourceSegments = computed(() => {
  const text = task.value?.source?.text ?? ''
  if (!text) return []
  const chars = Array.from(text)
  const spans = spanEntries(task.value?.evidence)
    .map((row) => ({ field: row.field, start: row.span.span[0], end: row.span.span[1] }))
    .filter((s) => s.start >= 0 && s.end <= chars.length && s.end > s.start)
    .sort((a, b) => a.start - b.start)

  const segments: { text: string; fields: string[] }[] = []
  let cursor = 0
  for (const span of spans) {
    if (span.start < cursor) continue
    if (span.start > cursor) {
      segments.push({ text: chars.slice(cursor, span.start).join(''), fields: [] })
    }
    segments.push({ text: chars.slice(span.start, span.end).join(''), fields: [span.field] })
    cursor = span.end
  }
  if (cursor < chars.length) {
    segments.push({ text: chars.slice(cursor).join(''), fields: [] })
  }
  return segments
})

/** 置信度分项：只有 #33 落库后才有 */
const explainRows = computed(() => {
  const explain = task.value?.evidence?.confidenceExplain
  if (!explain) return []
  return Object.entries(explain)
    .map(([key, node]) => ({
      key,
      label: PART_LABEL[key] ?? key,
      value: node.value,
      weight: node.weight,
      contribution: node.contribution,
    }))
    .sort((a, b) => b.contribution - a.contribution)
})

const confidenceTotal = computed(
  () => task.value?.evidence?.confidenceTotal ?? task.value?.confidence ?? null,
)

onMounted(load)
</script>

<template>
  <section>
    <header class="page-head">
      <div>
        <h1 class="page-head__title">任务详情</h1>
        <p class="page-head__sub">这条待办是从哪句话里捡出来的、凭什么这么判，都在这页</p>
      </div>
      <div class="page-head__extra">
        <RouterLink to="/inbox" class="mono">← 回收件箱</RouterLink>
      </div>
    </header>

    <el-alert v-if="error" type="error" :title="error" :closable="false" show-icon style="margin-bottom: 12px" />

    <div v-loading="loading">
      <template v-if="task">
        <div class="g-card" style="margin-bottom: 12px">
          <div class="detail__head">
            <h2 class="detail__title">{{ task.title }}</h2>
            <span class="pill pill--brand">{{ task.statusLabel }}</span>
          </div>
          <div class="detail__meta mono">
            <span v-if="task.typeLabel">类型 {{ task.typeLabel }}</span>
            <span>窗口 {{ formatTime(task.windowStart) }} → {{ formatTime(task.windowEnd) }}</span>
            <span v-if="task.deadline">截止 {{ formatTime(task.deadline) }}</span>
            <span v-if="task.timePrecision">时间精度 {{ task.timePrecision }}</span>
            <span v-if="confidenceTotal !== null">置信度 {{ (confidenceTotal * 100).toFixed(0) }}%</span>
          </div>
          <el-alert
            v-if="task.degradedReason"
            type="warning"
            :title="'降级识别：' + task.degradedReason"
            :closable="false"
            show-icon
            style="margin-top: 10px"
          />
        </div>

        <div class="g-card" style="margin-bottom: 12px">
          <h3 class="g-card__title" style="margin-bottom: 10px">来源原文与命中区间</h3>
          <p class="detail__source">
            <span
              v-for="(segment, index) in sourceSegments"
              :key="index"
              :class="segment.fields.length ? 'detail__mark' : ''"
            >{{ segment.text }}</span>
          </p>
          <div v-if="!sourceSegments.length" class="detail__muted">没有可用的来源原文</div>
          <div class="detail__spans mono">
            <span v-for="row in spanEntries(task.evidence)" :key="row.field">
              {{ row.field }} ← 「{{ row.span.text }}」
            </span>
          </div>
        </div>

        <div class="g-card">
          <h3 class="g-card__title" style="margin-bottom: 10px">判定依据</h3>
          <el-table v-if="explainRows.length" :data="explainRows" size="small">
            <el-table-column prop="label" label="分项" width="90" />
            <el-table-column prop="value" label="取值" width="90" />
            <el-table-column prop="weight" label="权重" width="90" />
            <el-table-column prop="contribution" label="贡献" width="90" />
            <el-table-column label="说明">
              <template #default="{ row }">
                {{ row.key }}：{{ row.value }} × {{ row.weight }} → 约 {{ row.contribution }}
              </template>
            </el-table-column>
          </el-table>
          <div v-else class="detail__muted">
            这条任务的置信度明细还没落库（#33 分项证据合入后才有）
          </div>
          <p v-if="task.evidence?.extractTrace" class="detail__muted mono" style="margin-top: 10px">
            抽取链路：{{ task.evidence.extractTrace.rule }} · 提示词
            {{ task.evidence.extractTrace.prompt }} · 用到模型：
            {{ task.evidence.extractTrace.modelUsed ? '是' : '否' }}
          </p>
        </div>

        <div v-if="revisions.length" class="g-card" style="margin-top: 12px">
          <h3 class="g-card__title" style="margin-bottom: 10px">变更时间线</h3>
          <ol class="timeline">
            <li v-for="revision in revisions" :key="revision.id" class="timeline__item">
              <span class="timeline__dot" />
              <div class="timeline__body">
                <div class="timeline__head">
                  <span class="timeline__action">{{ actionLabel(revision.action) }}</span>
                  <span class="mono detail__muted">v{{ revision.version }}</span>
                  <span class="mono detail__muted">{{ formatTime(revision.createdAt) }}</span>
                  <span v-if="revision.actor" class="mono detail__muted">{{ revision.actor }}</span>
                </div>
                <div v-if="changedFields(revision)" class="timeline__changed mono">
                  变更字段：{{ changedFields(revision) }}
                </div>
              </div>
            </li>
          </ol>
        </div>
        <p v-else-if="revisionUnavailable" class="detail__muted" style="margin-top: 12px">
          修订历史接口尚未上线（后端 #76 合入后可见）
        </p>
      </template>
    </div>
  </section>
</template>

<style scoped>
.detail__head {
  display: flex;
  align-items: center;
  gap: 12px;
}

.detail__title {
  margin: 0;
  font-size: 18px;
  font-weight: 600;
}

.detail__meta {
  display: flex;
  flex-wrap: wrap;
  gap: 12px;
  margin-top: 8px;
  font-size: 12px;
  color: #64748b;
}

.detail__source {
  margin: 0;
  padding: 12px 14px;
  border-radius: 10px;
  background: #f8fafc;
  border: 1px solid var(--g-line, #e2e8f0);
  line-height: 1.9;
  white-space: pre-wrap;
}

.detail__mark {
  background: #fde68a;
  border-radius: 3px;
  padding: 0 1px;
}

.detail__spans {
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
  margin-top: 10px;
  font-size: 12px;
  color: #64748b;
}

.detail__muted {
  font-size: 12px;
  color: #94a3b8;
}

.timeline {
  list-style: none;
  margin: 0;
  padding: 0 0 0 14px;
  border-left: 1px solid var(--g-line, #e2e8f0);
}

.timeline__item {
  position: relative;
  padding: 6px 0 10px 10px;
}

.timeline__dot {
  position: absolute;
  left: -5px;
  top: 12px;
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: #6366f1;
}

.timeline__head {
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
  align-items: baseline;
}

.timeline__action {
  font-weight: 600;
  font-size: 13px;
}

.timeline__changed {
  margin-top: 2px;
  font-size: 11px;
  color: #64748b;
}
</style>