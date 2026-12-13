<script setup lang="ts">
import { computed, ref } from 'vue'
import type { PlanItem } from '@/types/api'
import { dayKey, formatHm, isToday } from '@/utils/scheduleDates'
import {
  getCategoryPalette,
  type AllDayEntry,
  type DeadlineMarker,
} from '@/utils/scheduleMeta'

export interface MonthChipItem {
  key: string
  title: string
  timeLabel: string
  kind: 'plan' | 'deadline' | 'multiday'
  taskType?: string | null
  taskTypeLabel?: string | null
  plan?: PlanItem
  deadline?: DeadlineMarker
  allDayEntry?: AllDayEntry
}

const props = defineProps<{
  days: Date[]
  anchorMonth: number
  plans: PlanItem[]
  multiDayByDay: Record<string, AllDayEntry[]>
  deadlinesByDay: Record<string, DeadlineMarker[]>
  selectedPlanId?: string | null
  selectedDeadlineId?: string | null
}>()

const emit = defineEmits<{
  selectDay: [day: Date]
  selectPlan: [plan: PlanItem, anchorRect: DOMRect]
  selectDeadline: [marker: DeadlineMarker, anchorRect: DOMRect]
  selectMultiDay: [entry: AllDayEntry, event: MouseEvent]
}>()

const WEEK_HEADERS = ['周一', '周二', '周三', '周四', '周五', '周六', '周日']
const MAX_VISIBLE = 3
const expandedDayKey = ref<string | null>(null)

const itemsByDay = computed<Record<string, MonthChipItem[]>>(() => {
  const map: Record<string, MonthChipItem[]> = {}
  const push = (key: string, item: MonthChipItem) => {
    if (!map[key]) map[key] = []
    map[key].push(item)
  }

  const sortedPlans = [...props.plans].sort(
    (a, b) => new Date(a.start).getTime() - new Date(b.start).getTime(),
  )
  for (const plan of sortedPlans) {
    const start = new Date(plan.start)
    if (Number.isNaN(start.getTime())) continue
    push(dayKey(start), {
      key: `plan-${plan.id}`,
      title: plan.title?.trim() || '未命名日程',
      timeLabel: formatHm(start),
      kind: 'plan',
      taskType: plan.taskType,
      taskTypeLabel: plan.taskTypeLabel,
      plan,
    })
  }

  // 再追加截止红线与跨天事项
  for (const [key, markers] of Object.entries(props.deadlinesByDay)) {
    for (const marker of markers) {
      push(key, {
        key: `ddl-${marker.id}`,
        title: marker.title,
        timeLabel: `⚑ ${marker.timeLabel}`,
        kind: 'deadline',
        taskType: marker.taskType,
        taskTypeLabel: marker.taskTypeLabel,
        deadline: marker,
      })
    }
  }

  for (const [key, entries] of Object.entries(props.multiDayByDay)) {
    for (const entry of entries) {
      push(key, {
        key: `multi-${entry.id}`,
        title: entry.title,
        timeLabel: '跨天',
        kind: 'multiday',
        taskType: entry.taskType,
        taskTypeLabel: entry.taskTypeLabel,
        allDayEntry: entry,
      })
    }
  }
  return map
})

function chipStyle(item: MonthChipItem) {
  if (item.kind === 'deadline') {
    return {
      '--pill-bar': '#c27803',
      '--pill-bg': '#fffbeb',
      '--pill-text': '#92400e',
    }
  }
  const palette = getCategoryPalette(item.taskType, item.taskTypeLabel)
  return {
    '--pill-bar': palette.bar,
    '--pill-bg': palette.pillBg,
    '--pill-text': palette.text,
  }
}

function handleChipClick(item: MonthChipItem, event: MouseEvent) {
  event.stopPropagation()
  const target = event.currentTarget as HTMLElement | null
  if (item.plan && target) {
    emit('selectPlan', item.plan, target.getBoundingClientRect())
  } else if (item.deadline && target) {
    emit('selectDeadline', item.deadline, target.getBoundingClientRect())
  } else if (item.allDayEntry) {
    emit('selectMultiDay', item.allDayEntry, event)
  }
}

function toggleMore(key: string, event: MouseEvent) {
  event.stopPropagation()
  expandedDayKey.value = expandedDayKey.value === key ? null : key
}

const rowCount = computed(() => Math.ceil(props.days.length / 7))
</script>

<template>
  <div class="month-grid" @click="expandedDayKey = null">
    <div class="month-grid__head">
      <div v-for="(label, idx) in WEEK_HEADERS" :key="label" class="month-grid__wday" :class="{ 'is-weekend': idx >= 5 }">
        {{ label }}
      </div>
    </div>

    <div
      class="month-grid__body"
      :style="{ gridTemplateRows: `repeat(${rowCount}, minmax(112px, 1fr))` }"
    >
      <div
        v-for="day in days"
        :key="dayKey(day)"
        class="month-cell"
        :class="{
          'is-other-month': day.getMonth() !== anchorMonth,
          'is-today': isToday(day),
          'is-weekend': day.getDay() === 0 || day.getDay() === 6,
        }"
        @click="emit('selectDay', day)"
      >
        <div class="month-cell__top">
          <button
            type="button"
            class="month-cell__num"
            :title="`查看 ${day.getMonth() + 1}月${day.getDate()}日 日视图`"
            @click.stop="emit('selectDay', day)"
          >
            {{ day.getDate() === 1 ? `${day.getMonth() + 1}月1日` : day.getDate() }}
          </button>
          <span class="month-cell__hint">进入日视图</span>
        </div>

        <div class="month-cell__list">
          <button
            v-for="item in (itemsByDay[dayKey(day)] ?? []).slice(0, MAX_VISIBLE)"
            :key="item.key"
            type="button"
            class="month-pill"
            :class="{
              'is-selected':
                (item.plan && item.plan.id === selectedPlanId) ||
                (item.deadline && item.deadline.id === selectedDeadlineId),
            }"
            :style="chipStyle(item)"
            :title="`${item.timeLabel} ${item.title}`"
            @click="handleChipClick(item, $event)"
          >
            <span class="month-pill__dot" />
            <span class="month-pill__time mono">{{ item.timeLabel }}</span>
            <span class="month-pill__title">{{ item.title }}</span>
          </button>

          <button
            v-if="(itemsByDay[dayKey(day)]?.length ?? 0) > MAX_VISIBLE"
            type="button"
            class="month-cell__more"
            @click="toggleMore(dayKey(day), $event)"
          >
            +{{ (itemsByDay[dayKey(day)]?.length ?? 0) - MAX_VISIBLE }} 项
          </button>
        </div>

        <!-- 某日超出 3 项时的轻浮层 -->
        <div
          v-if="expandedDayKey === dayKey(day)"
          class="month-overflow"
          @click.stop
        >
          <div class="month-overflow__head">
            <span>{{ day.getMonth() + 1 }}月{{ day.getDate() }}日 · 共 {{ itemsByDay[dayKey(day)]?.length ?? 0 }} 项</span>
            <button type="button" class="month-overflow__jump" @click="emit('selectDay', day)">
              日视图 →
            </button>
          </div>
          <div class="month-overflow__list">
            <button
              v-for="item in itemsByDay[dayKey(day)] ?? []"
              :key="item.key"
              type="button"
              class="month-pill"
              :style="chipStyle(item)"
              @click="handleChipClick(item, $event)"
            >
              <span class="month-pill__dot" />
              <span class="month-pill__time mono">{{ item.timeLabel }}</span>
              <span class="month-pill__title">{{ item.title }}</span>
            </button>
          </div>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.month-grid {
  display: flex;
  flex-direction: column;
  background: var(--paper, #ffffff);
}

.month-grid__head {
  display: grid;
  grid-template-columns: repeat(7, minmax(0, 1fr));
  border-bottom: 1px solid var(--line, #e6ecea);
  background: var(--surface, #f8fafb);
}

.month-grid__wday {
  padding: 9px 10px;
  font-size: 12px;
  font-weight: 600;
  color: var(--ink-soft, #475569);
  text-align: center;
}

.month-grid__wday.is-weekend {
  color: var(--muted, #64748b);
}

.month-grid__body {
  display: grid;
  grid-template-columns: repeat(7, minmax(0, 1fr));
}

.month-cell {
  position: relative;
  display: flex;
  flex-direction: column;
  gap: 5px;
  padding: 7px 7px 8px;
  min-width: 0;
  border-right: 1px solid var(--line, #e6ecea);
  border-bottom: 1px solid var(--line, #e6ecea);
  background: var(--paper, #ffffff);
  cursor: pointer;
  transition: background-color 120ms ease;
}

.month-cell:nth-child(7n) {
  border-right: 0;
}

.month-cell.is-weekend {
  background: #fbfcfc;
}

.month-cell.is-other-month {
  background: #f8fafb;
}

.month-cell:hover {
  background: #f4f9f7;
}

.month-cell__top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 4px;
}

.month-cell__num {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 24px;
  height: 24px;
  padding: 0 5px;
  border: 0;
  border-radius: 999px;
  background: transparent;
  font-family: inherit;
  font-size: 12.5px;
  font-weight: 600;
  color: var(--ink, #1e293b);
  cursor: pointer;
}

.month-cell.is-other-month .month-cell__num {
  color: var(--subtle, #94a3b8);
  font-weight: 500;
}

.month-cell.is-today .month-cell__num {
  background: var(--pine, #1b6b5a);
  color: #ffffff;
}

.month-cell__hint {
  font-size: 10.5px;
  color: var(--pine, #1b6b5a);
  opacity: 0;
  transition: opacity 120ms ease;
  white-space: nowrap;
}

.month-cell:hover .month-cell__hint {
  opacity: 0.78;
}

.month-cell__list {
  display: flex;
  flex-direction: column;
  gap: 3px;
  min-width: 0;
}

.month-pill {
  display: flex;
  align-items: center;
  gap: 5px;
  width: 100%;
  min-width: 0;
  padding: 2.5px 6px;
  border: 0;
  border-radius: 6px;
  background: var(--pill-bg);
  color: var(--ink, #1e293b);
  font-family: inherit;
  font-size: 11.5px;
  line-height: 1.35;
  text-align: left;
  cursor: pointer;
  transition: filter 120ms ease, box-shadow 120ms ease;
}

.month-pill:hover {
  filter: brightness(0.95);
}

.month-pill.is-selected {
  box-shadow: 0 0 0 1.5px var(--pill-bar);
}

.month-pill.is-ai-preview {
  border: 1px dashed var(--pine, #1b6b5a);
}

.month-pill.is-dimmed {
  opacity: 0.56;
}

.month-pill__dot {
  width: 5px;
  height: 5px;
  border-radius: 999px;
  background: var(--pill-bar);
  flex-shrink: 0;
}

.month-pill__time {
  flex-shrink: 0;
  font-size: 10.5px;
  color: var(--pill-text);
  font-variant-numeric: tabular-nums;
}

.month-pill__title {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-weight: 500;
}

.month-cell__more {
  align-self: flex-start;
  margin-top: 1px;
  padding: 1px 6px;
  border: 0;
  border-radius: 5px;
  background: transparent;
  font-family: inherit;
  font-size: 11px;
  font-weight: 600;
  color: var(--pine, #1b6b5a);
  cursor: pointer;
}

.month-cell__more:hover {
  background: var(--pine-soft, #edf6f3);
}

.month-overflow {
  position: absolute;
  left: 4px;
  right: 4px;
  top: 4px;
  z-index: 25;
  min-width: 190px;
  padding: 8px;
  border-radius: 12px;
  background: var(--paper, #ffffff);
  border: 1px solid var(--line-strong, #d5dfdc);
  box-shadow: 0 12px 28px rgba(15, 35, 30, 0.14);
}

.month-overflow__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 6px;
  font-size: 11.5px;
  font-weight: 600;
  color: var(--ink-soft, #475569);
}

.month-overflow__jump {
  border: 0;
  background: transparent;
  padding: 0;
  font-family: inherit;
  font-size: 11.5px;
  color: var(--pine, #1b6b5a);
  cursor: pointer;
}

.month-overflow__list {
  display: flex;
  flex-direction: column;
  gap: 4px;
  max-height: 210px;
  overflow-y: auto;
}
</style>
