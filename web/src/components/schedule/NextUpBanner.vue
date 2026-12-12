<script setup lang="ts">
import { computed } from 'vue'
import type { PlanItem } from '@/types/api'
import { formatTimeRange } from '@/utils/scheduleDates'
import { getCategoryPalette } from '@/utils/scheduleMeta'

const props = defineProps<{
  plan: PlanItem | null
  nowMs: number
}>()

const emit = defineEmits<{
  locate: [plan: PlanItem]
  dismiss: [planId: string]
}>()

const palette = computed(() =>
  props.plan ? getCategoryPalette(props.plan.taskType, props.plan.taskTypeLabel) : null,
)

const countdownText = computed(() => {
  if (!props.plan) return ''
  const startMs = new Date(props.plan.start).getTime()
  const diffMin = (startMs - props.nowMs) / 60_000
  if (diffMin <= 0) return '正在进行'
  if (diffMin < 1) return '即将开始（不足 1 分钟）'
  return `${Math.ceil(diffMin)} 分钟后开始`
})

const timeRange = computed(() =>
  props.plan ? formatTimeRange(props.plan.start, props.plan.end) : '',
)
</script>

<template>
  <transition name="nextup-slide">
    <div
      v-if="plan"
      class="nextup"
      role="status"
      :style="palette ? { '--nu-accent': palette.bar } : undefined"
    >
      <div class="nextup__main" @click="emit('locate', plan)">
        <span class="nextup__pulse" aria-hidden="true" />
        <span class="nextup__tag">即将开始</span>
        <span class="nextup__countdown">{{ countdownText }}</span>
        <span class="nextup__sep" aria-hidden="true">·</span>
        <span class="nextup__time mono">{{ timeRange }}</span>
        <strong class="nextup__title">{{ plan.title?.trim() || '未命名日程' }}</strong>
        <span v-if="plan.place" class="nextup__place">{{ plan.place }}</span>
      </div>

      <div class="nextup__actions">
        <button type="button" class="nextup__jump" @click="emit('locate', plan)">
          定位日程
        </button>
        <button
          type="button"
          class="nextup__close"
          aria-label="关闭临近提示"
          @click="emit('dismiss', plan.id)"
        >
          ×
        </button>
      </div>
    </div>
  </transition>
</template>

<style scoped>
.nextup {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 12px;
  padding: 9px 12px 9px 14px;
  border-radius: 12px;
  background: var(--pine-soft, #edf6f3);
  border: 1px solid var(--pine-border, #cbe5dc);
  box-shadow: 0 2px 8px rgba(27, 107, 90, 0.06);
}

.nextup__main {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 7px;
  min-width: 0;
  flex: 1;
  cursor: pointer;
}

.nextup__pulse {
  width: 8px;
  height: 8px;
  border-radius: 999px;
  background: var(--nu-accent, #1b6b5a);
  box-shadow: 0 0 0 3px rgba(27, 107, 90, 0.2);
  flex-shrink: 0;
}

.nextup__tag {
  padding: 1.5px 7px;
  border-radius: 999px;
  background: var(--pine, #1b6b5a);
  color: #ffffff;
  font-size: 11px;
  font-weight: 600;
  flex-shrink: 0;
}

.nextup__countdown {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--pine-deep, #145346);
  white-space: nowrap;
}

.nextup__sep {
  color: var(--pine-border, #cbe5dc);
}

.nextup__time {
  font-size: 12px;
  color: var(--ink-soft, #475569);
  font-variant-numeric: tabular-nums;
}

.nextup__title {
  font-size: 13px;
  font-weight: 600;
  color: var(--ink, #1e293b);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  max-width: 360px;
}

.nextup__place {
  padding: 1px 7px;
  border-radius: 6px;
  background: rgba(255, 255, 255, 0.8);
  border: 1px solid var(--pine-border, #cbe5dc);
  font-size: 11.5px;
  color: var(--ink-soft, #475569);
  max-width: 180px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.nextup__actions {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
}

.nextup__jump {
  padding: 4px 10px;
  border-radius: 8px;
  border: 1px solid var(--pine-border, #cbe5dc);
  background: var(--paper, #ffffff);
  color: var(--pine, #1b6b5a);
  font-family: inherit;
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
  transition: background-color 120ms ease, border-color 120ms ease;
}

.nextup__jump:hover {
  background: var(--pine, #1b6b5a);
  border-color: var(--pine, #1b6b5a);
  color: #ffffff;
}

.nextup__close {
  width: 24px;
  height: 24px;
  border: 0;
  border-radius: 6px;
  background: transparent;
  color: var(--muted, #64748b);
  font-size: 17px;
  line-height: 1;
  cursor: pointer;
}

.nextup__close:hover {
  background: rgba(255, 255, 255, 0.7);
  color: var(--ink, #1e293b);
}

.nextup-slide-enter-active,
.nextup-slide-leave-active {
  transition: opacity 180ms ease, transform 180ms ease;
}

.nextup-slide-enter-from,
.nextup-slide-leave-to {
  opacity: 0;
  transform: translateY(-6px);
}
</style>
