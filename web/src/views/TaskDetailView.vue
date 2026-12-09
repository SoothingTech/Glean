<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRoute } from 'vue-router'
import { getTask } from '@/api/tasks'
import { notifyError } from '@/api/http'
import type { TaskDetailFull, TaskEvidence } from '@/types/api'

const route = useRoute()
const task = ref<TaskDetailFull | null>(null)
const loading = ref(false)
const error = ref<string | null>(null)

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
</style>
