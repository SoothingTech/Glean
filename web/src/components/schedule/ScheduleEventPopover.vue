<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import type {
  MoveFeedbackSource,
  PlanItem,
  TaskDetailFull,
} from '@/types/api'
import { copyToClipboard } from '@/utils/format'
import { highlightSourceText } from '@/utils/inboxLabels'
import {
  addDays,
  dayKey,
  formatDeadlineLabel,
  formatDurationLabel,
  formatFullDateRange,
  formatHm,
  MANUAL_END_MINUTES,
  MANUAL_START_MINUTES,
  MAX_PLAN_MINUTES,
  minutesOfDay,
  startOfDay,
  toOffsetIso,
  weekdayShort,
} from '@/utils/scheduleDates'
import {
  extractScheduleKeyFields,
  formatTaskSourceLine,
  getAiPlanReason,
  getCategoryPalette,
  type DeadlineMarker,
} from '@/utils/scheduleMeta'

export interface PopoverRect {
  top: number
  left: number
  right: number
  bottom: number
  width: number
  height: number
}

export interface PopoverTaskActionTarget {
  taskId: string
  planId?: string | null
  taskVersion?: number | null
  title: string
}

const props = defineProps<{
  plan: PlanItem | null
  deadlineItem?: DeadlineMarker | null
  anchorRect: PopoverRect | null
  taskDetail: TaskDetailFull | null
  detailLoading: boolean
  actionBusy: boolean
}>()

const emit = defineEmits<{
  close: []
  move: [plan: PlanItem, startIso: string, endIso: string, feedbackSource: MoveFeedbackSource]
  done: [target: PopoverTaskActionTarget]
  replanSingle: [plan: PlanItem]
  goArrange: []
  reopen: [target: PopoverTaskActionTarget]
  remove: [target: PopoverTaskActionTarget]
}>()

const popRef = ref<HTMLElement | null>(null)
const sourceExpanded = ref(false)
const customEditOpen = ref(false)
const editDate = ref('')
const editStart = ref('')
const editEnd = ref('')
const editError = ref('')

const popTop = ref(80)
const popLeft = ref(80)
const positioned = ref(false)

const isVisible = computed(() =>
  Boolean((props.plan || props.deadlineItem) && props.anchorRect),
)
const isPureDeadline = computed(() => !props.plan && Boolean(props.deadlineItem))
const activeTaskId = computed(
  () => props.plan?.taskId ?? props.deadlineItem?.taskId ?? '',
)

const palette = computed(() =>
  getCategoryPalette(
    props.plan?.taskType ??
      props.deadlineItem?.taskType ??
      props.taskDetail?.type,
    props.plan?.taskTypeLabel ??
      props.deadlineItem?.taskTypeLabel ??
      props.taskDetail?.typeLabel,
  ),
)

const accentColors = computed(() => {
  if (isPureDeadline.value) {
    return {
      accent: '#d99b26',
      soft: '#fffbeb',
      border: '#f2d590',
      text: '#92400e',
    }
  }
  return {
    accent: palette.value.bar,
    soft: palette.value.bg,
    border: palette.value.border,
    text: palette.value.text,
  }
})

const displayTitle = computed(
  () =>
    props.plan?.title?.trim() ||
    props.deadlineItem?.title?.trim() ||
    props.taskDetail?.title?.trim() ||
    '未命名日程',
)

const effectiveDeadline = computed(
  () =>
    props.plan?.deadline ??
    props.deadlineItem?.deadlineIso ??
    props.taskDetail?.deadline ??
    null,
)
const effectivePlace = computed(
  () =>
    props.taskDetail?.placeText?.trim() ||
    props.taskDetail?.placeName?.trim() ||
    props.plan?.place?.trim() ||
    props.deadlineItem?.place?.trim() ||
    null,
)

const sourceText = computed(
  () =>
    props.taskDetail?.source?.text?.trim() ||
    props.plan?.sourceSnippet?.trim() ||
    props.deadlineItem?.sourceSnippet?.trim() ||
    '',
)
const sourceLine = computed(() => formatTaskSourceLine(props.taskDetail?.source))
const highlightedSegments = computed(() =>
  highlightSourceText(
    sourceText.value,
    props.taskDetail?.evidence as Record<string, unknown> | undefined,
  ),
)
const keyFields = computed(() => extractScheduleKeyFields(sourceText.value, effectivePlace.value))
/** 仅当 scheduleSource === 'AI' 且 aiPlanReason 非空时渲染绿色 AI 排程说明；RULE/MANUAL 彻底隐藏 */
const aiReason = computed(() => (props.plan ? getAiPlanReason(props.plan) : ''))
const dateRangeText = computed(() =>
  props.plan ? formatFullDateRange(props.plan.start, props.plan.end) : '',
)
const durationText = computed(() =>
  props.plan ? formatDurationLabel(props.plan.start, props.plan.end) : '',
)

const fullDeadlineDateText = computed(() => {
  if (!effectiveDeadline.value) return ''
  const d = new Date(effectiveDeadline.value)
  if (Number.isNaN(d.getTime())) return effectiveDeadline.value
  return `${d.getMonth() + 1}月${d.getDate()}日 ${weekdayShort(d)} · ${formatHm(d)}`
})

const actionTarget = computed<PopoverTaskActionTarget>(() => ({
  taskId: activeTaskId.value,
  planId: props.plan?.id ?? props.deadlineItem?.planId ?? null,
  taskVersion:
    props.taskDetail?.version ??
    props.plan?.taskVersion ??
    props.deadlineItem?.taskVersion ??
    null,
  title: displayTitle.value,
}))

function syncEditDraft() {
  if (!props.plan) return
  const s = new Date(props.plan.start)
  const e = new Date(props.plan.end)
  if (!Number.isNaN(s.getTime()) && !Number.isNaN(e.getTime())) {
    editDate.value = dayKey(s)
    editStart.value = formatHm(s)
    editEnd.value = formatHm(e)
  }
  editError.value = ''
}

function updatePosition() {
  if (!props.anchorRect || !popRef.value) return
  const vw = window.innerWidth
  const vh = window.innerHeight
  const margin = 12
  const gap = 10
  const rect = popRef.value.getBoundingClientRect()
  const w = rect.width || 376
  const h = rect.height || 340

  let left = props.anchorRect.right + gap
  if (left + w > vw - margin) {
    const leftSide = props.anchorRect.left - w - gap
    if (leftSide >= margin) {
      left = leftSide
    } else {
      left = Math.max(margin, Math.min(vw - w - margin, props.anchorRect.left))
    }
  }

  let top = props.anchorRect.top - 12
  if (top + h > vh - margin) {
    top = vh - h - margin
  }
  if (top < margin) {
    top = margin
  }

  popLeft.value = Math.round(left)
  popTop.value = Math.round(top)
  positioned.value = true
}

watch(
  () => [
    props.plan?.id,
    props.plan?.start,
    props.plan?.end,
    props.deadlineItem?.id,
    props.anchorRect,
  ],
  async () => {
    sourceExpanded.value = false
    customEditOpen.value = false
    syncEditDraft()
    if (isVisible.value) {
      positioned.value = false
      await nextTick()
      updatePosition()
    }
  },
  { immediate: true },
)

watch(
  () => [sourceExpanded.value, customEditOpen.value, props.detailLoading, props.taskDetail?.id],
  async () => {
    if (!isVisible.value) return
    await nextTick()
    updatePosition()
  },
)

function quickShift(deltaMinutes: number, shiftDays = 0) {
  if (!props.plan || props.actionBusy) return
  const s = new Date(props.plan.start)
  const e = new Date(props.plan.end)
  if (Number.isNaN(s.getTime()) || Number.isNaN(e.getTime())) return
  const durationMs = Math.max(e.getTime() - s.getTime(), 5 * 60_000)
  let nextStart = new Date(s.getTime() + deltaMinutes * 60_000)
  if (shiftDays !== 0) {
    const baseDay = addDays(startOfDay(s), shiftDays)
    nextStart = new Date(
      baseDay.getFullYear(),
      baseDay.getMonth(),
      baseDay.getDate(),
      s.getHours(),
      s.getMinutes(),
      0,
      0,
    )
  }
  const nextEnd = new Date(nextStart.getTime() + durationMs)
  emit('move', props.plan, toOffsetIso(nextStart), toOffsetIso(nextEnd), 'QUICK_NUDGE')
}

function applyCustomTime() {
  if (!props.plan || props.actionBusy) return
  editError.value = ''
  if (!editDate.value || !editStart.value || !editEnd.value) {
    editError.value = '请完整选择日期与起止时间'
    return
  }
  const [y, m, d] = editDate.value.split('-').map(Number)
  const [sh, sm] = editStart.value.split(':').map(Number)
  const [eh, em] = editEnd.value.split(':').map(Number)
  const nextStart = new Date(y, m - 1, d, sh, sm, 0, 0)
  const nextEnd = new Date(y, m - 1, d, eh, em, 0, 0)
  if (nextEnd <= nextStart) {
    editError.value = '结束时间必须晚于开始时间'
    return
  }
  const durMin = (nextEnd.getTime() - nextStart.getTime()) / 60_000
  if (durMin > MAX_PLAN_MINUTES) {
    editError.value = '单次安排时长不能超过 4 小时'
    return
  }
  const sMin = minutesOfDay(nextStart)
  const eMin = minutesOfDay(nextEnd)
  if (sMin < MANUAL_START_MINUTES || eMin > MANUAL_END_MINUTES) {
    editError.value = '改期时间需在 06:00–23:30 之间'
    return
  }
  const origStart = new Date(props.plan.start)
  const origEnd = new Date(props.plan.end)
  const origDurMin = Math.round((origEnd.getTime() - origStart.getTime()) / 60_000)
  const startUnchanged = Math.abs(nextStart.getTime() - origStart.getTime()) < 60_000
  const feedbackSource: MoveFeedbackSource =
    startUnchanged && Math.abs(durMin - origDurMin) >= 5 ? 'RESIZE_DURATION' : 'QUICK_NUDGE'
  emit('move', props.plan, toOffsetIso(nextStart), toOffsetIso(nextEnd), feedbackSource)
  customEditOpen.value = false
}

function onKeyDown(event: KeyboardEvent) {
  if (event.key === 'Escape' && isVisible.value) {
    emit('close')
  }
}

function onDocumentPointerDown(event: PointerEvent) {
  if (!isVisible.value || !popRef.value) return
  const target = event.target as HTMLElement | null
  if (!target) return
  if (popRef.value.contains(target)) return
  if (target.closest('.el-popper, .el-message-box, .el-overlay')) return
  emit('close')
}

onMounted(() => {
  window.addEventListener('keydown', onKeyDown)
  window.addEventListener('resize', updatePosition)
  document.addEventListener('pointerdown', onDocumentPointerDown, true)
})

onBeforeUnmount(() => {
  window.removeEventListener('keydown', onKeyDown)
  window.removeEventListener('resize', updatePosition)
  document.removeEventListener('pointerdown', onDocumentPointerDown, true)
})
</script>

<template>
  <Teleport to="body">
    <transition name="pop-fade">
      <div
        v-if="isVisible"
        ref="popRef"
        class="ev-pop"
        :style="{
          top: `${popTop}px`,
          left: `${popLeft}px`,
          visibility: positioned ? 'visible' : 'hidden',
          '--pop-accent': accentColors.accent,
          '--pop-soft': accentColors.soft,
          '--pop-border': accentColors.border,
          '--pop-text': accentColors.text,
        }"
        role="dialog"
        aria-modal="false"
        :aria-label="displayTitle"
      >
        <!-- 分区 1：标题、日期时间、快捷微调 / 截止红线 -->
        <div class="ev-pop__head">
          <div class="ev-pop__title-wrap">
            <div class="ev-pop__badges">
              <span v-if="isPureDeadline" class="ev-pop__cat ev-pop__cat--ddl">
                <span aria-hidden="true">⚑</span>
                截止红线
              </span>
              <span class="ev-pop__cat">
                <span class="ev-pop__cat-dot" :style="{ background: palette.bar }" />
                {{ palette.label }}
              </span>
            </div>
            <h3 class="ev-pop__title">{{ displayTitle }}</h3>
          </div>
          <button type="button" class="ev-pop__close" aria-label="关闭详情" @click="emit('close')">
            ×
          </button>
        </div>

        <div class="ev-pop__body">
          <!-- 纯截止事项时间区 -->
          <div v-if="isPureDeadline" class="ev-pop__time-block">
            <div class="ev-pop__ddl ev-pop__ddl--hero">
              <span class="ev-pop__ddl-badge">⚑ 截止时间</span>
              <span class="mono">{{ fullDeadlineDateText }}</span>
            </div>
          </div>

          <!-- 已排程日程时间区 -->
          <div v-else-if="plan" class="ev-pop__time-block">
            <div class="ev-pop__time-row">
              <svg class="ev-pop__ico" viewBox="0 0 20 20" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round">
                <circle cx="10" cy="10" r="7.5" />
                <path d="M10 6v4.2l2.8 1.6" />
              </svg>
              <span class="ev-pop__time-text">{{ dateRangeText }}</span>
              <span class="ev-pop__dur mono">{{ durationText }}</span>
            </div>

            <div class="ev-pop__nudge">
              <span class="ev-pop__nudge-label">快捷微调</span>
              <button type="button" class="nudge-chip" :disabled="actionBusy" @click="quickShift(-15)">
                -15分
              </button>
              <button type="button" class="nudge-chip" :disabled="actionBusy" @click="quickShift(15)">
                +15分
              </button>
              <button type="button" class="nudge-chip" :disabled="actionBusy" @click="quickShift(60)">
                +1小时
              </button>
              <button type="button" class="nudge-chip" :disabled="actionBusy" @click="quickShift(0, 1)">
                移至明天
              </button>
              <button
                type="button"
                class="nudge-chip nudge-chip--ghost"
                :class="{ 'is-open': customEditOpen }"
                :disabled="actionBusy"
                @click="customEditOpen = !customEditOpen"
              >
                自定义
              </button>
            </div>

            <div v-if="customEditOpen" class="ev-pop__custom">
              <div class="ev-pop__custom-grid">
                <input v-model="editDate" type="date" class="ev-input" aria-label="日期" />
                <input v-model="editStart" type="time" step="60" class="ev-input mono" aria-label="开始时间" />
                <span class="ev-pop__tilde">–</span>
                <input v-model="editEnd" type="time" step="60" class="ev-input mono" aria-label="结束时间" />
              </div>
              <p v-if="editError" class="ev-pop__err">{{ editError }}</p>
              <div class="ev-pop__custom-actions">
                <el-button size="small" text @click="customEditOpen = false">取消</el-button>
                <el-button size="small" type="primary" :loading="actionBusy" @click="applyCustomTime">
                  应用时间
                </el-button>
              </div>
            </div>

            <div v-if="effectiveDeadline" class="ev-pop__ddl">
              <span class="ev-pop__ddl-badge">⚑ 截止</span>
              <span>{{ formatDeadlineLabel(effectiveDeadline) }}</span>
            </div>
          </div>

          <!-- 分区 2：AI 排程说明（仅当 scheduleSource === 'AI' 且 aiPlanReason 非空时展示；规则与手动彻底隐藏） -->
          <section v-if="aiReason" class="ev-pop__reason">
            <div class="ev-pop__section-label">
              <svg class="ev-pop__spark" viewBox="0 0 20 20" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round">
                <path d="M10 2.5l1.6 4.4L16 8.5l-4.4 1.6L10 14.5l-1.6-4.4L4 8.5l4.4-1.6L10 2.5z" />
              </svg>
              <span>AI 排程说明</span>
            </div>
            <p class="ev-pop__reason-text">{{ aiReason }}</p>
          </section>

          <!-- 分区 3：关键字段高亮 + 可折叠原始采集信息 -->
          <section v-if="keyFields.length > 0" class="ev-pop__keys">
            <div v-for="field in keyFields" :key="`${field.kind}-${field.value}`" class="key-pill" :class="`key-pill--${field.kind}`">
              <span class="key-pill__label">{{ field.label }}</span>
              <a
                v-if="field.href"
                :href="field.href"
                target="_blank"
                rel="noopener noreferrer"
                class="key-pill__val key-pill__link"
                :title="field.value"
              >
                {{ field.value }}
              </a>
              <span v-else class="key-pill__val" :class="{ mono: field.kind === 'code' || field.kind === 'meeting' }">
                {{ field.value }}
              </span>
              <button
                type="button"
                class="key-pill__copy"
                :title="`复制${field.label}`"
                @click="copyToClipboard(field.value, `已复制${field.label}`)"
              >
                复制
              </button>
            </div>
          </section>

          <section class="ev-pop__source">
            <button
              type="button"
              class="ev-pop__source-toggle"
              :aria-expanded="sourceExpanded"
              @click="sourceExpanded = !sourceExpanded"
            >
              <span>原始采集信息</span>
              <span class="ev-pop__source-right">
                <span v-if="detailLoading" class="ev-pop__loading">读取中…</span>
                <span v-else-if="sourceLine" class="ev-pop__src-mini">{{ sourceLine.badge }}</span>
                <svg
                  class="ev-pop__chev"
                  :class="{ 'is-open': sourceExpanded }"
                  viewBox="0 0 20 20"
                  fill="none"
                  stroke="currentColor"
                  stroke-width="1.8"
                  stroke-linecap="round"
                  stroke-linejoin="round"
                >
                  <path d="M6 8l4 4 4-4" />
                </svg>
              </span>
            </button>

            <div v-if="sourceExpanded" class="ev-pop__source-body">
              <div v-if="detailLoading" class="ev-pop__muted">正在加载原始采集信息…</div>
              <template v-else>
                <div v-if="sourceLine" class="ev-pop__src-meta">
                  <span class="ev-pop__src-badge">{{ sourceLine.badge }}</span>
                  <span>{{ sourceLine.text }}</span>
                </div>
                <p v-if="sourceText" class="ev-pop__raw">
                  <span
                    v-for="(seg, idx) in highlightedSegments"
                    :key="idx"
                    :class="seg.kind !== 'plain' ? `hl hl--${seg.kind}` : ''"
                  >{{ seg.text }}</span>
                </p>
                <p v-else class="ev-pop__muted">暂无原始采集正文</p>
                <p v-if="taskDetail?.note" class="ev-pop__note">
                  <strong>备注：</strong>{{ taskDetail.note }}
                </p>
                <div class="ev-pop__source-foot">
                  <button
                    v-if="sourceText"
                    type="button"
                    class="ev-pop__link-btn"
                    @click="copyToClipboard(sourceText, '已复制原文')"
                  >
                    复制原文
                  </button>
                  <RouterLink
                    v-if="activeTaskId"
                    :to="{ name: 'task-detail', params: { id: activeTaskId } }"
                    class="ev-pop__link-btn"
                  >
                    查看完整溯源 →
                  </RouterLink>
                </div>
              </template>
            </div>
          </section>
        </div>

        <!-- 分区 4：快捷操作栏（单条突发顺延留在详情页，纯截止事项统一跳转「日程安排」） -->
        <footer class="ev-pop__foot">
          <div class="ev-pop__foot-main">
            <el-button
              size="small"
              type="primary"
              :loading="actionBusy"
              @click="emit('done', actionTarget)"
            >
              标记已完成
            </el-button>
            <el-tooltip
              v-if="plan"
              content="按当前排程设定将此条顺延至下一个空闲时段"
              placement="top"
              :show-after="300"
            >
              <el-button
                size="small"
                :loading="actionBusy"
                @click="emit('replanSingle', plan)"
              >
                顺延重排
              </el-button>
            </el-tooltip>
            <el-tooltip
              v-else
              content="前往「日程安排」工作台为待排事项规划时间"
              placement="top"
              :show-after="300"
            >
              <el-button
                size="small"
                :disabled="actionBusy"
                @click="emit('goArrange')"
              >
                前往日程安排 →
              </el-button>
            </el-tooltip>
            <el-tooltip content="移出当前日程，退回待办收件箱重新确认" placement="top" :show-after="300">
              <el-button
                size="small"
                :loading="actionBusy"
                @click="emit('reopen', actionTarget)"
              >
                退回收件箱
              </el-button>
            </el-tooltip>
          </div>
          <el-button
            size="small"
            text
            type="danger"
            :disabled="actionBusy"
            @click="emit('remove', actionTarget)"
          >
            删除
          </el-button>
        </footer>
      </div>
    </transition>
  </Teleport>
</template>

<style scoped>
.ev-pop {
  position: fixed;
  z-index: 2050;
  width: 382px;
  max-width: calc(100vw - 24px);
  max-height: min(640px, calc(100vh - 24px));
  display: flex;
  flex-direction: column;
  background: var(--paper, #ffffff);
  border: 1px solid var(--line-strong, #d5dfdc);
  border-top: 3px solid var(--pop-accent);
  border-radius: 14px;
  box-shadow: 0 18px 42px rgba(15, 35, 30, 0.16), 0 2px 8px rgba(15, 35, 30, 0.06);
  overflow: hidden;
}

.ev-pop__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 10px;
  padding: 14px 14px 10px 16px;
  border-bottom: 1px solid var(--line, #e6ecea);
}

.ev-pop__title-wrap {
  min-width: 0;
  flex: 1;
}

.ev-pop__badges {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  margin-bottom: 6px;
}

.ev-pop__cat {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 2px 8px;
  border-radius: 999px;
  background: var(--pop-soft);
  border: 1px solid var(--pop-border);
  color: var(--pop-text);
  font-size: 11px;
  font-weight: 600;
}

.ev-pop__cat--ddl {
  background: #fffbeb;
  border-color: #f2d590;
  color: #b45309;
}

.ev-pop__cat--ai {
  background: var(--pine, #1b6b5a);
  border-color: var(--pine, #1b6b5a);
  color: #ffffff;
}

.ev-pop__preview-diff {
  font-size: 12px;
  color: var(--muted, #64748b);
  padding: 4px 8px;
  border-radius: 7px;
  background: var(--surface, #f8fafb);
  border: 1px dashed var(--line-strong, #d5dfdc);
}

.ev-pop__foot--preview {
  justify-content: center;
}

.ev-pop__preview-hint {
  font-size: 11.5px;
  color: var(--muted, #64748b);
}

.ev-pop__cat-dot {
  width: 6px;
  height: 6px;
  border-radius: 999px;
}

.ev-pop__title {
  margin: 0;
  font-size: 15.5px;
  font-weight: 700;
  line-height: 1.4;
  color: var(--ink, #1e293b);
  word-break: break-word;
}

.ev-pop__close {
  flex-shrink: 0;
  width: 26px;
  height: 26px;
  border: 0;
  border-radius: 8px;
  background: transparent;
  color: var(--muted, #64748b);
  font-size: 18px;
  line-height: 1;
  cursor: pointer;
}

.ev-pop__close:hover {
  background: var(--surface, #f8fafb);
  color: var(--ink, #1e293b);
}

.ev-pop__body {
  flex: 1;
  overflow-y: auto;
  padding: 12px 16px 14px;
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.ev-pop__time-block {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.ev-pop__time-row {
  display: flex;
  align-items: center;
  gap: 7px;
  font-size: 13px;
  color: var(--ink, #1e293b);
  font-weight: 500;
}

.ev-pop__ico {
  width: 15px;
  height: 15px;
  color: var(--muted, #64748b);
  flex-shrink: 0;
}

.ev-pop__dur {
  margin-left: auto;
  font-size: 11.5px;
  color: var(--muted, #64748b);
  background: var(--neutral-soft, #f1f5f9);
  padding: 1px 7px;
  border-radius: 999px;
}

.ev-pop__nudge {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 5px;
}

.ev-pop__nudge-label {
  font-size: 11.5px;
  color: var(--muted, #64748b);
  margin-right: 2px;
}

.nudge-chip {
  padding: 3px 8px;
  border-radius: 7px;
  border: 1px solid var(--line, #e6ecea);
  background: var(--surface, #f8fafb);
  color: var(--ink-soft, #475569);
  font-family: inherit;
  font-size: 11.5px;
  font-weight: 500;
  cursor: pointer;
  transition: border-color 120ms ease, background-color 120ms ease, color 120ms ease;
}

.nudge-chip:hover:not(:disabled) {
  border-color: var(--pine-border, #cbe5dc);
  background: var(--pine-soft, #edf6f3);
  color: var(--pine, #1b6b5a);
}

.nudge-chip:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.nudge-chip--ghost.is-open {
  border-color: var(--pine, #1b6b5a);
  color: var(--pine, #1b6b5a);
  background: var(--pine-soft, #edf6f3);
}

.ev-pop__custom {
  padding: 9px 10px;
  border-radius: 10px;
  background: var(--surface, #f8fafb);
  border: 1px solid var(--line, #e6ecea);
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.ev-pop__custom-grid {
  display: flex;
  align-items: center;
  gap: 6px;
}

.ev-input {
  height: 30px;
  padding: 0 7px;
  border: 1px solid var(--line-strong, #d5dfdc);
  border-radius: 7px;
  background: var(--paper, #ffffff);
  color: var(--ink, #1e293b);
  font-family: inherit;
  font-size: 12px;
  min-width: 0;
}

.ev-input[type='date'] {
  flex: 1.25;
}

.ev-input[type='time'] {
  flex: 1;
}

.ev-pop__tilde {
  color: var(--muted, #64748b);
  font-size: 12px;
}

.ev-pop__err {
  margin: 0;
  font-size: 11.5px;
  color: var(--danger, #dc2626);
}

.ev-pop__custom-actions {
  display: flex;
  justify-content: flex-end;
  gap: 6px;
}

.ev-pop__ddl {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  align-self: flex-start;
  padding: 3px 9px;
  border-radius: 8px;
  background: var(--warn-soft, #fffbeb);
  border: 1px solid var(--warn-border, #fde68a);
  color: var(--warn, #b45309);
  font-size: 12px;
  font-weight: 500;
}

.ev-pop__ddl--hero {
  width: 100%;
  padding: 8px 11px;
  font-size: 13px;
  font-weight: 600;
}

.ev-pop__ddl-badge {
  font-size: 11px;
  font-weight: 700;
}

.ev-pop__reason {
  padding: 10px 12px;
  border-radius: 10px;
  background: var(--pine-soft, #edf6f3);
  border: 1px solid var(--pine-border, #cbe5dc);
}

.ev-pop__section-label {
  display: flex;
  align-items: center;
  gap: 5px;
  font-size: 11.5px;
  font-weight: 600;
  color: var(--pine, #1b6b5a);
  margin-bottom: 4px;
}

.ev-pop__spark {
  width: 14px;
  height: 14px;
}

.ev-pop__reason-text {
  margin: 0;
  font-size: 12.5px;
  line-height: 1.55;
  color: var(--ink-soft, #475569);
}

.ev-pop__keys {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.key-pill {
  display: flex;
  align-items: center;
  gap: 7px;
  padding: 6px 9px;
  border-radius: 9px;
  background: #f8fafb;
  border: 1px solid var(--line, #e6ecea);
  font-size: 12px;
}

.key-pill--code {
  background: #f2f9f7;
  border-color: var(--pine-border, #cbe5dc);
}

.key-pill__label {
  flex-shrink: 0;
  padding: 1px 6px;
  border-radius: 5px;
  background: var(--paper, #ffffff);
  border: 1px solid var(--line, #e6ecea);
  font-size: 11px;
  font-weight: 600;
  color: var(--ink-soft, #475569);
}

.key-pill--code .key-pill__label {
  color: var(--pine, #1b6b5a);
  border-color: var(--pine-border, #cbe5dc);
}

.key-pill__val {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-weight: 600;
  color: var(--ink, #1e293b);
}

.key-pill__link {
  color: var(--pine, #1b6b5a);
  text-decoration: underline;
  text-underline-offset: 2px;
}

.key-pill__copy {
  flex-shrink: 0;
  padding: 2px 7px;
  border: 1px solid var(--line, #e6ecea);
  border-radius: 6px;
  background: var(--paper, #ffffff);
  color: var(--pine, #1b6b5a);
  font-family: inherit;
  font-size: 11px;
  font-weight: 600;
  cursor: pointer;
}

.key-pill__copy:hover {
  background: var(--pine-soft, #edf6f3);
  border-color: var(--pine-border, #cbe5dc);
}

.ev-pop__source {
  border: 1px solid var(--line, #e6ecea);
  border-radius: 10px;
  overflow: hidden;
  background: var(--paper, #ffffff);
}

.ev-pop__source-toggle {
  width: 100%;
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 8px 11px;
  border: 0;
  background: var(--surface, #f8fafb);
  color: var(--ink-soft, #475569);
  font-family: inherit;
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
}

.ev-pop__source-toggle:hover {
  color: var(--ink, #1e293b);
}

.ev-pop__source-right {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.ev-pop__loading {
  font-size: 11px;
  font-weight: 400;
  color: var(--muted, #64748b);
}

.ev-pop__src-mini {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 18px;
  height: 18px;
  border-radius: 5px;
  background: var(--pine-soft, #edf6f3);
  color: var(--pine, #1b6b5a);
  font-size: 10px;
  font-weight: 700;
}

.ev-pop__chev {
  width: 15px;
  height: 15px;
  color: var(--muted, #64748b);
  transition: transform 150ms ease;
}

.ev-pop__chev.is-open {
  transform: rotate(180deg);
}

.ev-pop__source-body {
  padding: 10px 11px;
  border-top: 1px solid var(--line, #e6ecea);
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.ev-pop__src-meta {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 11.5px;
  color: var(--muted, #64748b);
}

.ev-pop__src-badge {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  padding: 1px 5px;
  border-radius: 5px;
  background: var(--neutral-soft, #f1f5f9);
  color: var(--ink-soft, #475569);
  font-size: 10.5px;
  font-weight: 700;
}

.ev-pop__raw {
  margin: 0;
  padding: 8px 10px;
  border-radius: 8px;
  background: #f8fafc;
  border: 1px solid var(--line, #e6ecea);
  font-size: 12.5px;
  line-height: 1.65;
  color: var(--ink, #1e293b);
  white-space: pre-wrap;
  word-break: break-word;
}

.hl {
  border-radius: 3px;
  padding: 0 2px;
}

.hl--time {
  background: #fef3c7;
  color: #92400e;
}

.hl--place {
  background: #e0f2fe;
  color: #075985;
}

.hl--event {
  background: #e6f4ef;
  color: #145346;
}

.ev-pop__note {
  margin: 0;
  font-size: 12px;
  color: var(--ink-soft, #475569);
}

.ev-pop__muted {
  margin: 0;
  font-size: 12px;
  color: var(--muted, #64748b);
}

.ev-pop__source-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.ev-pop__link-btn {
  border: 0;
  background: transparent;
  padding: 0;
  font-family: inherit;
  font-size: 11.5px;
  font-weight: 500;
  color: var(--pine, #1b6b5a);
  cursor: pointer;
}

.ev-pop__link-btn:hover {
  text-decoration: underline;
}

.ev-pop__foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 10px 12px 10px 14px;
  border-top: 1px solid var(--line, #e6ecea);
  background: #fafcfb;
}

.ev-pop__foot-main {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.pop-fade-enter-active,
.pop-fade-leave-active {
  transition: opacity 130ms ease, transform 130ms ease;
}

.pop-fade-enter-from,
.pop-fade-leave-to {
  opacity: 0;
  transform: scale(0.97) translateY(3px);
}
</style>
