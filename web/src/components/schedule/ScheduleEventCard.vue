<script setup lang="ts">
import { computed } from 'vue'
import type { PlanItem } from '@/types/api'
import { copyToClipboard } from '@/utils/format'
import { formatDeadlineLabel, formatTimeRange } from '@/utils/scheduleDates'
import {
  extractScheduleKeyFields,
  getAiPlanReason,
  getCategoryPalette,
} from '@/utils/scheduleMeta'

const props = defineProps<{
  plan: PlanItem
  heightPx: number
  viewMode: 'week' | 'day'
  isDraggingOrigin?: boolean
  isSelected?: boolean
  isHighlighted?: boolean
  resizable?: boolean
}>()

const emit = defineEmits<{
  openDetail: [event: MouseEvent | KeyboardEvent]
  rightDragStart: [event: PointerEvent]
  resizeStart: [event: PointerEvent, edge: 'top' | 'bottom']
}>()

const palette = computed(() => getCategoryPalette(props.plan.taskType, props.plan.taskTypeLabel))
const displayTitle = computed(() => props.plan.title?.trim() || '未命名日程')
const timeRange = computed(() => formatTimeRange(props.plan.start, props.plan.end))
const isDay = computed(() => props.viewMode === 'day')
/** 周视图高度 < 44px 切换为单行紧凑模式，将全部水平宽度留给标题 */
const isWeekCompact = computed(() => !isDay.value && props.heightPx < 44)
const isWeekTall = computed(() => !isDay.value && props.heightPx >= 68)

/** 日视图第二行展示关键信息徽章（取件码、会议号、链接、地点）或简短排程说明 */
const dayKeyFields = computed(() => {
  if (!isDay.value) return []
  return extractScheduleKeyFields(props.plan.sourceSnippet, props.plan.place).slice(0, 2)
})

const dayReasonHint = computed(() => {
  if (!isDay.value) return ''
  const aiReason = getAiPlanReason(props.plan)
  if (aiReason) return aiReason
  if (props.plan.deadline) return `截止于 ${formatDeadlineLabel(props.plan.deadline)}`
  return '左键查看完整详情 · 右键拖动改期'
})

const hoverTitle = computed(() => {
  return `${displayTitle.value}（${timeRange.value}）· 左键查看详情，右键拖动改期，左键拖动上下边缘调时长`
})

const cardStyle = computed(() => ({
  '--ev-bar': palette.value.bar,
  '--ev-bg': palette.value.bg,
  '--ev-border': palette.value.border,
  '--ev-hover-border': palette.value.hoverBorder,
  '--ev-text': palette.value.text,
  '--ev-pill-bg': palette.value.pillBg,
}))

function onPointerDown(event: PointerEvent) {
  if (event.button === 2) {
    event.preventDefault()
    emit('rightDragStart', event)
  }
}

function onClick(event: MouseEvent) {
  if (event.button !== 0) return
  emit('openDetail', event)
}

function onResizePointerDown(edge: 'top' | 'bottom', event: PointerEvent) {
  // 严格仅响应左键；右键（button === 2）绝不阻止冒泡，确保卡片任意位置右键拖动都只触发平移改期
  if (event.button !== 0) return
  event.preventDefault()
  event.stopPropagation()
  emit('resizeStart', event, edge)
}
</script>

<template>
  <article
    class="sched-card"
    :class="{
      'is-day': isDay,
      'is-compact': isWeekCompact,
      'is-tall': isWeekTall,
      'is-origin': isDraggingOrigin,
      'is-selected': isSelected,
      'is-highlighted': isHighlighted,
    }"
    :style="cardStyle"
    :title="hoverTitle"
    role="button"
    tabindex="0"
    @pointerdown="onPointerDown"
    @click="onClick"
    @contextmenu.prevent.stop
    @keydown.enter.prevent="emit('openDetail', $event)"
    @keydown.space.prevent="emit('openDetail', $event)"
  >
    <!-- 上边缘拉伸热区（仅左键有效；右键正常冒泡至卡片触发平移） -->
    <div
      v-if="resizable && !isDraggingOrigin"
      class="sched-card__resize sched-card__resize--top"
      title="左键拖动上边缘调整开始时间"
      @pointerdown="onResizePointerDown('top', $event)"
      @click.stop
      @contextmenu.prevent.stop
    >
      <span class="sched-card__resize-grip" />
    </div>

    <!-- 日视图：双行富信息排版 -->
    <template v-if="isDay">
      <div class="sched-card__day-row1">
        <span class="sched-card__cat">{{ palette.label }}</span>
        <span class="sched-card__title">{{ displayTitle }}</span>
        <span class="sched-card__time mono">{{ timeRange }}</span>
      </div>
      <div class="sched-card__day-row2">
        <template v-if="dayKeyFields.length > 0">
          <button
            v-for="field in dayKeyFields"
            :key="`${field.kind}-${field.value}`"
            type="button"
            class="sched-card__kv"
            :class="`sched-card__kv--${field.kind}`"
            :title="`点击复制${field.label}：${field.value}`"
            @click.stop="copyToClipboard(field.value, `已复制${field.label}`)"
            @pointerdown.stop
          >
            <span class="sched-card__kv-k">{{ field.label }}</span>
            <span class="sched-card__kv-v" :class="{ mono: field.kind === 'code' || field.kind === 'meeting' }">
              {{ field.value }}
            </span>
          </button>
          <span v-if="plan.deadline" class="sched-card__ddl">
            截止 {{ formatDeadlineLabel(plan.deadline) }}
          </span>
        </template>
        <span v-else class="sched-card__sub">{{ dayReasonHint }}</span>
      </div>
    </template>

    <!-- 周视图紧凑短卡片（<44px）：全部宽度留给标题 -->
    <template v-else-if="isWeekCompact">
      <div class="sched-card__inline">
        <span class="sched-card__title">{{ displayTitle }}</span>
      </div>
    </template>

    <!-- 周视图常规卡片：标题 + 时间段 -->
    <template v-else>
      <div class="sched-card__title-row">
        <span class="sched-card__title">{{ displayTitle }}</span>
      </div>
      <div class="sched-card__time mono">{{ timeRange }}</div>
    </template>

    <!-- 下边缘拉伸热区（仅左键有效；右键正常冒泡至卡片触发平移） -->
    <div
      v-if="resizable && !isDraggingOrigin"
      class="sched-card__resize sched-card__resize--bottom"
      title="左键拖动下边缘调整结束时间"
      @pointerdown="onResizePointerDown('bottom', $event)"
      @click.stop
      @contextmenu.prevent.stop
    >
      <span class="sched-card__resize-grip" />
    </div>
  </article>
</template>

<style scoped>
.sched-card {
  position: relative;
  display: flex;
  flex-direction: column;
  justify-content: flex-start;
  gap: 2px;
  width: 100%;
  height: 100%;
  padding: 5px 8px 6px 9px;
  border-radius: 8px;
  background: var(--ev-bg);
  border: 1px solid var(--ev-border);
  border-left: 3.5px solid var(--ev-bar);
  color: var(--ink, #1e293b);
  cursor: pointer;
  user-select: none;
  overflow: hidden;
  touch-action: none;
  box-shadow: 0 1px 2px rgba(15, 35, 30, 0.04);
  transition: border-color 120ms ease, box-shadow 140ms ease, background-color 120ms ease;
}

.sched-card:hover {
  border-color: var(--ev-hover-border);
  border-left-color: var(--ev-bar);
  box-shadow: 0 3px 10px rgba(15, 35, 30, 0.08);
  z-index: 4;
}

.sched-card.is-selected {
  border-color: var(--ev-bar);
  box-shadow: 0 0 0 2px rgba(27, 107, 90, 0.18), 0 4px 12px rgba(15, 35, 30, 0.1);
  z-index: 5;
}

.sched-card.is-origin {
  opacity: 0.42;
  background: repeating-linear-gradient(
    -45deg,
    rgba(27, 107, 90, 0.03),
    rgba(27, 107, 90, 0.03) 4px,
    transparent 4px,
    transparent 8px
  );
  border: 1.5px dashed var(--ev-bar);
  box-shadow: none;
}

.sched-card.is-highlighted {
  animation: schedCardPulse 1.1s ease-in-out 2;
  border-color: var(--pine, #1b6b5a);
  z-index: 6;
}

/* AI 生成中：弹性块轻微呼吸态，固定块保持静止 */
.sched-card.is-ai-thinking {
  animation: schedAiBreath 1.5s ease-in-out infinite;
  border-color: var(--pine-border, #cbe5dc);
}

@keyframes schedAiBreath {
  0%,
  100% {
    opacity: 0.96;
    box-shadow: 0 0 0 1px rgba(27, 107, 90, 0.12);
  }
  50% {
    opacity: 0.64;
    box-shadow: 0 0 0 3px rgba(27, 107, 90, 0.16);
  }
}

/* 预览态：固定日程轻微降透明度 */
.sched-card.is-ai-dimmed {
  opacity: 0.56;
  cursor: default;
}

/* 预览态：被移动块的原位置淡灰虚影 */
.sched-card.is-ai-origin-ghost {
  opacity: 0.36;
  background: repeating-linear-gradient(
    -45deg,
    rgba(148, 163, 184, 0.08),
    rgba(148, 163, 184, 0.08) 4px,
    transparent 4px,
    transparent 8px
  );
  border: 1.5px dashed #cbd5e1;
  border-left: 2px dashed #94a3b8;
  box-shadow: none;
  cursor: default;
  transition: opacity 150ms ease, border-color 150ms ease, box-shadow 150ms ease;
}

.sched-card.is-ai-origin-ghost.is-ai-origin-highlighted {
  opacity: 0.85;
  border-color: var(--pine, #1b6b5a);
  border-left-color: var(--pine, #1b6b5a);
  background: rgba(237, 246, 243, 0.52);
  box-shadow: 0 0 0 2px rgba(27, 107, 90, 0.18);
  z-index: 6;
}

/* 预览态：AI 新排/移动块（虚线边框 + 浅绿微透底色 + ✨ 标记） */
.sched-card.is-ai-preview {
  background: rgba(237, 246, 243, 0.92);
  border: 1.5px dashed var(--pine, #1b6b5a);
  border-left: 3.5px dashed var(--pine, #1b6b5a);
  box-shadow: 0 2px 10px rgba(27, 107, 90, 0.1);
}

.sched-card.is-ai-preview:hover {
  background: rgba(227, 243, 237, 0.98);
  border-color: var(--pine-deep, #145346);
  box-shadow: 0 4px 14px rgba(27, 107, 90, 0.16);
}

.sched-card__title-row {
  display: flex;
  align-items: center;
  gap: 3px;
  min-width: 0;
}

.sched-card__spark {
  flex-shrink: 0;
  font-size: 11px;
  line-height: 1;
}

.sched-card__ai-tag {
  flex-shrink: 0;
  padding: 1px 6px;
  border-radius: 999px;
  background: var(--pine, #1b6b5a);
  color: #ffffff;
  font-size: 10.5px;
  font-weight: 600;
  line-height: 1.4;
}

.sched-card__ai-tag.is-rule {
  background: #64748b;
}

.sched-card__new-tag {
  flex-shrink: 0;
  padding: 1px 6px;
  border-radius: 999px;
  background: #ffffff;
  border: 1px solid var(--pine-border, #cbe5dc);
  color: var(--pine, #1b6b5a);
  font-size: 10.5px;
  font-weight: 600;
  line-height: 1.4;
}

@keyframes schedCardPulse {
  0%,
  100% {
    box-shadow: 0 0 0 2px rgba(27, 107, 90, 0.2);
  }
  50% {
    box-shadow: 0 0 0 6px rgba(27, 107, 90, 0.34);
  }
}

/* 周视图紧凑单行模式 */
.sched-card.is-compact {
  flex-direction: row;
  align-items: center;
  padding: 2px 6px 2px 7px;
}

.sched-card__inline {
  display: flex;
  align-items: center;
  width: 100%;
  min-width: 0;
}

/* 日视图双行舒展排版 */
.sched-card.is-day {
  padding: 7px 11px 8px 12px;
  gap: 5px;
  border-radius: 10px;
  border-left-width: 4px;
}

.sched-card__day-row1 {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}

.sched-card__cat {
  flex-shrink: 0;
  padding: 1px 7px;
  border-radius: 999px;
  background: var(--ev-pill-bg);
  border: 1px solid var(--ev-border);
  color: var(--ev-text);
  font-size: 11px;
  font-weight: 600;
  line-height: 1.45;
}

.sched-card.is-day .sched-card__title {
  flex: 1;
  min-width: 0;
  font-size: 13.5px;
  font-weight: 600;
  line-height: 1.35;
}

.sched-card.is-day .sched-card__time {
  flex-shrink: 0;
  font-size: 12px;
  font-weight: 500;
  opacity: 0.9;
}

.sched-card__day-row2 {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
  overflow: hidden;
}

.sched-card__kv {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  max-width: 240px;
  padding: 1px 7px;
  border-radius: 6px;
  border: 1px solid var(--ev-border);
  background: rgba(255, 255, 255, 0.85);
  color: var(--ink-soft, #475569);
  font-family: inherit;
  font-size: 11px;
  line-height: 1.45;
  cursor: pointer;
  flex-shrink: 0;
  transition: border-color 120ms ease, background-color 120ms ease;
}

.sched-card__kv:hover {
  border-color: var(--ev-bar);
  background: #ffffff;
}

.sched-card__kv--code {
  color: var(--ev-text);
  font-weight: 600;
}

.sched-card__kv-k {
  opacity: 0.78;
  flex-shrink: 0;
}

.sched-card__kv-v {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-weight: 600;
}

.sched-card__ddl {
  flex-shrink: 0;
  padding: 1px 6px;
  border-radius: 6px;
  background: var(--warn-soft, #fffbeb);
  border: 1px solid var(--warn-border, #fde68a);
  color: var(--warn, #b45309);
  font-size: 11px;
  font-weight: 500;
}

.sched-card__sub {
  font-size: 11.5px;
  line-height: 1.35;
  color: var(--muted, #64748b);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

/* 通用标题与时间样式 */
.sched-card__title {
  font-size: 12.5px;
  font-weight: 600;
  line-height: 1.3;
  color: var(--ink, #1e293b);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.sched-card.is-tall .sched-card__title {
  white-space: normal;
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
}

.sched-card.is-compact .sched-card__title {
  flex: 1;
  min-width: 0;
  font-size: 12px;
  line-height: 1.2;
}

.sched-card__time {
  font-size: 11px;
  line-height: 1.25;
  color: var(--ev-text);
  opacity: 0.82;
  white-space: nowrap;
  font-variant-numeric: tabular-nums;
}

.sched-card__resize {
  position: absolute;
  left: 0;
  right: 0;
  height: 6px;
  display: flex;
  justify-content: center;
  cursor: ns-resize;
  z-index: 4;
  transition: background-color 120ms ease;
}

.sched-card.is-day .sched-card__resize {
  height: 7px;
}

.sched-card.is-compact .sched-card__resize {
  height: 5px;
}

.sched-card__resize--top {
  top: 0;
  align-items: flex-start;
  padding-top: 2px;
}

.sched-card__resize--bottom {
  bottom: 0;
  align-items: flex-end;
  padding-bottom: 2px;
}

.sched-card__resize-grip {
  width: 26px;
  height: 2.5px;
  border-radius: 999px;
  background: var(--ev-bar);
  opacity: 0;
  transition: opacity 120ms ease, width 120ms ease, background-color 120ms ease;
}

.sched-card:hover .sched-card__resize-grip,
.sched-card.is-selected .sched-card__resize-grip {
  opacity: 0.45;
}

.sched-card__resize--top:hover {
  box-shadow: inset 0 2px 0 var(--ev-bar);
  background: linear-gradient(180deg, rgba(27, 107, 90, 0.14), transparent);
}

.sched-card__resize--bottom:hover {
  box-shadow: inset 0 -2px 0 var(--ev-bar);
  background: linear-gradient(0deg, rgba(27, 107, 90, 0.14), transparent);
}

.sched-card__resize:hover .sched-card__resize-grip {
  width: 38px;
  opacity: 0.95;
}
</style>
