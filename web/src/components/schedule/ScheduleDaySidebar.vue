<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import type { PlanItem } from '@/types/api'
import { copyToClipboard } from '@/utils/format'
import {
  addMonths,
  dayKey,
  formatTimeRange,
  getScheduleRange,
  isSameDay,
  isToday,
  startOfMonth,
} from '@/utils/scheduleDates'
import {
  extractScheduleKeyFields,
  getCategoryPalette,
  type AllDayEntry,
  type DeadlineMarker,
} from '@/utils/scheduleMeta'

const props = defineProps<{
  anchor: Date
  plans: PlanItem[]
  deadlines: DeadlineMarker[]
  multiDayEntries: AllDayEntry[]
  markedDayKeys: Set<string>
  highlightedPlanId?: string | null
  highlightedDeadlineId?: string | null
  busy?: boolean
}>()

const emit = defineEmits<{
  selectDate: [date: Date]
  browseMonth: [monthStart: Date]
  focusPlan: [plan: PlanItem]
  completePlan: [plan: PlanItem]
  focusDeadline: [marker: DeadlineMarker]
  openDeadlineDetail: [marker: DeadlineMarker, event: MouseEvent]
  completeDeadline: [marker: DeadlineMarker]
  selectMultiDay: [entry: AllDayEntry, event: MouseEvent]
}>()

const WEEK_LABELS = ['一', '二', '三', '四', '五', '六', '日']

/** 迷你月历当前浏览的月份（与选中日期解耦，切月不强行跳转当日） */
const miniMonth = ref<Date>(startOfMonth(props.anchor))

watch(
  () => `${props.anchor.getFullYear()}-${props.anchor.getMonth()}`,
  () => {
    const next = startOfMonth(props.anchor)
    if (
      next.getFullYear() !== miniMonth.value.getFullYear() ||
      next.getMonth() !== miniMonth.value.getMonth()
    ) {
      miniMonth.value = next
      emit('browseMonth', next)
    }
  },
)

const miniDays = computed(() => getScheduleRange('month', miniMonth.value).days)
const miniMonthTitle = computed(
  () => `${miniMonth.value.getFullYear()}年${miniMonth.value.getMonth() + 1}月`,
)

function shiftMiniMonth(delta: number) {
  const next = startOfMonth(addMonths(miniMonth.value, delta))
  miniMonth.value = next
  emit('browseMonth', next)
}

function resetMiniToToday() {
  const today = new Date()
  miniMonth.value = startOfMonth(today)
  emit('browseMonth', miniMonth.value)
  emit('selectDate', today)
}

const sortedPlans = computed(() =>
  [...props.plans].sort((a, b) => new Date(a.start).getTime() - new Date(b.start).getTime()),
)

const sortedDeadlines = computed(() =>
  [...props.deadlines].sort((a, b) => a.minutes - b.minutes),
)

const agendaRows = computed(() =>
  sortedPlans.value.map((plan) => ({
    plan,
    palette: getCategoryPalette(plan.taskType, plan.taskTypeLabel),
    timeRange: formatTimeRange(plan.start, plan.end),
    keyFields: extractScheduleKeyFields(plan.sourceSnippet, plan.place).slice(0, 2),
  })),
)

const summaryText = computed(() => {
  const pCount = sortedPlans.value.length
  const dCount = sortedDeadlines.value.length
  if (pCount === 0 && dCount === 0 && props.multiDayEntries.length === 0) return '暂无安排'
  const parts: string[] = []
  if (pCount > 0) parts.push(`${pCount} 项安排`)
  if (dCount > 0) parts.push(`${dCount} 项截止`)
  if (parts.length === 0 && props.multiDayEntries.length > 0) {
    parts.push(`${props.multiDayEntries.length} 项跨天`)
  }
  return parts.join(' · ')
})
</script>

<template>
  <aside class="day-side" aria-label="当日聚焦侧栏">
    <!-- 卡片 1：迷你月历 -->
    <section class="side-card">
      <header class="mini-head">
        <h2 class="mini-head__title">{{ miniMonthTitle }}</h2>
        <div class="mini-head__nav">
          <button
            type="button"
            class="mini-nav-btn"
            aria-label="上个月"
            title="上个月"
            @click="shiftMiniMonth(-1)"
          >
            ‹
          </button>
          <button
            type="button"
            class="mini-nav-btn mini-nav-btn--today"
            title="回到今天"
            @click="resetMiniToToday"
          >
            今
          </button>
          <button
            type="button"
            class="mini-nav-btn"
            aria-label="下个月"
            title="下个月"
            @click="shiftMiniMonth(1)"
          >
            ›
          </button>
        </div>
      </header>

      <div class="mini-grid mini-grid--head">
        <span v-for="w in WEEK_LABELS" :key="w" class="mini-wday">{{ w }}</span>
      </div>

      <div class="mini-grid mini-grid--days">
        <button
          v-for="day in miniDays"
          :key="dayKey(day)"
          type="button"
          class="mini-day"
          :class="{
            'is-other': day.getMonth() !== miniMonth.getMonth(),
            'is-today': isToday(day),
            'is-selected': isSameDay(day, anchor),
          }"
          @click="emit('selectDate', day)"
        >
          <span class="mini-day__num mono">{{ day.getDate() }}</span>
          <span
            class="mini-day__dot"
            :class="{ 'is-visible': markedDayKeys.has(dayKey(day)) }"
            aria-hidden="true"
          />
        </button>
      </div>
    </section>

    <!-- 卡片 2：当日清单 -->
    <section class="side-card side-card--agenda">
      <header class="agenda-head">
        <h2 class="agenda-head__title">当日清单</h2>
        <span class="agenda-head__count mono">{{ summaryText }}</span>
      </header>

      <div
        v-if="agendaRows.length === 0 && sortedDeadlines.length === 0 && multiDayEntries.length === 0"
        class="agenda-empty"
      >
        <div class="agenda-empty__ico" aria-hidden="true">
          <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round">
            <rect x="3" y="4" width="18" height="17" rx="3" />
            <path d="M8 2v4M16 2v4M3 10h18" />
            <path d="M9.5 15l1.8 1.8 3.4-3.6" />
          </svg>
        </div>
        <p class="agenda-empty__title">这一天还没有安排</p>
        <p class="agenda-empty__sub">可在待办信箱确认碎片事项，或前往日程安排统一规划。</p>
        <div class="agenda-empty__actions">
          <RouterLink to="/arrange" class="agenda-empty__cta">前往日程安排 →</RouterLink>
          <RouterLink to="/inbox" class="agenda-empty__cta agenda-empty__cta--sub">待办信箱</RouterLink>
        </div>
      </div>

      <div v-else class="agenda-body">
        <!-- 当日排程项 -->
        <ul v-if="agendaRows.length > 0" class="agenda-list">
          <li
            v-for="row in agendaRows"
            :key="row.plan.id"
            class="agenda-item"
            :class="{ 'is-active': highlightedPlanId === row.plan.id }"
            :style="{ '--ag-bar': row.palette.bar, '--ag-soft': row.palette.pillBg, '--ag-text': row.palette.text }"
          >
            <button
              type="button"
              class="agenda-check"
              title="标记已完成"
              aria-label="标记已完成"
              :disabled="busy"
              @click.stop="emit('completePlan', row.plan)"
            >
              <svg viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">
                <path d="M3.5 8.5l3 3 6-6.5" />
              </svg>
            </button>

            <div
              class="agenda-main"
              role="button"
              tabindex="0"
              @click="emit('focusPlan', row.plan)"
              @keydown.enter.prevent="emit('focusPlan', row.plan)"
            >
              <div class="agenda-meta">
                <span class="agenda-time mono">{{ row.timeRange }}</span>
                <span class="agenda-cat">{{ row.palette.label }}</span>
              </div>
              <div class="agenda-title">{{ row.plan.title?.trim() || '未命名日程' }}</div>
              <div v-if="row.keyFields.length > 0" class="agenda-keys">
                <button
                  v-for="field in row.keyFields"
                  :key="`${field.kind}-${field.value}`"
                  type="button"
                  class="agenda-kv"
                  :class="`agenda-kv--${field.kind}`"
                  :title="`点击复制${field.label}：${field.value}`"
                  @click.stop="copyToClipboard(field.value, `已复制${field.label}`)"
                >
                  <span class="agenda-kv__k">{{ field.label }}</span>
                  <span class="agenda-kv__v" :class="{ mono: field.kind === 'code' || field.kind === 'meeting' }">
                    {{ field.value }}
                  </span>
                  <span class="agenda-kv__copy">复制</span>
                </button>
              </div>
            </div>
          </li>
        </ul>

        <!-- 当日截止红线（点击定位左侧时间轴旗标，支持快捷完成与查看详情） -->
        <div v-if="sortedDeadlines.length > 0" class="agenda-ddl-sec">
          <div class="agenda-ddl-sec__label">当日截止（点击定位时间线）</div>
          <div
            v-for="marker in sortedDeadlines"
            :key="marker.id"
            class="agenda-ddl-row"
            :class="{ 'is-active': highlightedDeadlineId === marker.id }"
          >
            <button
              type="button"
              class="agenda-check agenda-check--ddl"
              title="标记已完成"
              aria-label="标记已完成"
              :disabled="busy"
              @click.stop="emit('completeDeadline', marker)"
            >
              <svg viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">
                <path d="M3.5 8.5l3 3 6-6.5" />
              </svg>
            </button>
            <button
              type="button"
              class="agenda-ddl-item"
              :title="`定位到 ${marker.timeLabel} 截止红线`"
              @click="emit('focusDeadline', marker)"
            >
              <span class="agenda-ddl-tag" aria-hidden="true">⚑</span>
              <span class="agenda-ddl-time mono">{{ marker.timeLabel }}</span>
              <span class="agenda-ddl-title">{{ marker.title }}</span>
            </button>
            <button
              type="button"
              class="agenda-ddl-detail"
              title="查看详情"
              @click.stop="emit('openDeadlineDetail', marker, $event)"
            >
              详情
            </button>
          </div>
        </div>

        <!-- 跨天事项 -->
        <div v-if="multiDayEntries.length > 0" class="agenda-ddl-sec">
          <div class="agenda-ddl-sec__label">跨天事项</div>
          <button
            v-for="entry in multiDayEntries"
            :key="entry.id"
            type="button"
            class="agenda-multi-item"
            @click="emit('selectMultiDay', entry, $event)"
          >
            <span class="agenda-multi-tag">跨天</span>
            <span class="agenda-ddl-title">{{ entry.title }}</span>
            <span class="agenda-ddl-time mono">{{ entry.timeLabel }}</span>
          </button>
        </div>
      </div>
    </section>
  </aside>
</template>

<style scoped>
.day-side {
  width: 350px;
  flex-shrink: 0;
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.side-card {
  background: var(--paper, #ffffff);
  border: 1px solid var(--line, #e6ecea);
  border-radius: var(--radius-card, 16px);
  box-shadow: var(--shadow-card, 0 2px 12px rgba(15, 35, 30, 0.04));
  padding: 15px 16px;
}

.side-card--agenda {
  display: flex;
  flex-direction: column;
  max-height: clamp(320px, calc(100vh - 460px), 520px);
  padding-bottom: 12px;
}

.mini-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 10px;
}

.mini-head__title {
  margin: 0;
  font-size: 14.5px;
  font-weight: 700;
  color: var(--ink, #1e293b);
}

.mini-head__nav {
  display: inline-flex;
  align-items: center;
  gap: 3px;
}

.mini-nav-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 24px;
  height: 24px;
  padding: 0 5px;
  border: 1px solid var(--line, #e6ecea);
  border-radius: 7px;
  background: var(--surface, #f8fafb);
  color: var(--ink-soft, #475569);
  font-family: inherit;
  font-size: 13px;
  font-weight: 600;
  cursor: pointer;
  transition: border-color 120ms ease, color 120ms ease, background-color 120ms ease;
}

.mini-nav-btn--today {
  font-size: 11.5px;
}

.mini-nav-btn:hover {
  border-color: var(--pine-border, #cbe5dc);
  background: var(--pine-soft, #edf6f3);
  color: var(--pine, #1b6b5a);
}

.mini-grid {
  display: grid;
  grid-template-columns: repeat(7, minmax(0, 1fr));
  gap: 2px;
}

.mini-grid--head {
  margin-bottom: 4px;
}

.mini-wday {
  text-align: center;
  font-size: 11px;
  font-weight: 500;
  color: var(--muted, #64748b);
  padding: 2px 0;
}

.mini-day {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 2px;
  height: 34px;
  border: 1px solid transparent;
  border-radius: 9px;
  background: transparent;
  color: var(--ink, #1e293b);
  font-family: inherit;
  cursor: pointer;
  transition: background-color 120ms ease, border-color 120ms ease;
}

.mini-day:hover {
  background: var(--surface, #f8fafb);
}

.mini-day.is-other {
  color: var(--subtle, #94a3b8);
}

.mini-day.is-today {
  background: var(--pine-soft, #edf6f3);
  border-color: var(--pine-border, #cbe5dc);
  color: var(--pine, #1b6b5a);
  font-weight: 600;
}

.mini-day.is-selected {
  background: var(--pine, #1b6b5a);
  border-color: var(--pine, #1b6b5a);
  color: #ffffff;
  font-weight: 700;
}

.mini-day__num {
  font-size: 12px;
  line-height: 1;
}

.mini-day__dot {
  width: 4px;
  height: 4px;
  border-radius: 999px;
  background: transparent;
}

.mini-day__dot.is-visible {
  background: #488c7d;
}

.mini-day.is-selected .mini-day__dot.is-visible {
  background: rgba(255, 255, 255, 0.9);
}

.agenda-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 10px;
  padding-bottom: 9px;
  border-bottom: 1px solid var(--line, #e6ecea);
}

.agenda-head__title {
  margin: 0;
  font-size: 14.5px;
  font-weight: 700;
  color: var(--ink, #1e293b);
}

.agenda-head__count {
  font-size: 11.5px;
  color: var(--muted, #64748b);
}

.agenda-body {
  flex: 1;
  overflow-y: auto;
  padding-right: 2px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.agenda-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.agenda-item {
  display: flex;
  align-items: flex-start;
  gap: 9px;
  padding: 9px 10px;
  border-radius: 11px;
  border: 1px solid var(--line, #e6ecea);
  border-left: 3px solid var(--ag-bar);
  background: #fafcfb;
  transition: border-color 140ms ease, background-color 140ms ease, box-shadow 140ms ease;
}

.agenda-item:hover {
  background: var(--paper, #ffffff);
  border-color: var(--pine-border, #cbe5dc);
  border-left-color: var(--ag-bar);
  box-shadow: 0 3px 10px rgba(15, 35, 30, 0.05);
}

.agenda-item.is-active {
  background: var(--pine-soft, #edf6f3);
  border-color: var(--pine, #1b6b5a);
}

.agenda-check {
  flex-shrink: 0;
  width: 20px;
  height: 20px;
  margin-top: 2px;
  padding: 0;
  border-radius: 999px;
  border: 1.5px solid var(--line-strong, #d5dfdc);
  background: var(--paper, #ffffff);
  color: transparent;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
  transition: border-color 140ms ease, background-color 140ms ease, color 140ms ease;
}

.agenda-check svg {
  width: 11px;
  height: 11px;
}

.agenda-check:hover:not(:disabled) {
  border-color: var(--pine, #1b6b5a);
  background: var(--pine-soft, #edf6f3);
  color: var(--pine, #1b6b5a);
}

.agenda-check:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.agenda-main {
  flex: 1;
  min-width: 0;
  cursor: pointer;
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.agenda-meta {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
}

.agenda-time {
  font-size: 11.5px;
  font-weight: 500;
  color: var(--muted, #64748b);
  font-variant-numeric: tabular-nums;
}

.agenda-cat {
  padding: 0.5px 6px;
  border-radius: 999px;
  background: var(--ag-soft);
  color: var(--ag-text);
  font-size: 10.5px;
  font-weight: 600;
}

.agenda-title {
  font-size: 13px;
  font-weight: 600;
  line-height: 1.4;
  color: var(--ink, #1e293b);
  word-break: break-word;
}

.agenda-keys {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
  margin-top: 2px;
}

.agenda-kv {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  max-width: 100%;
  padding: 2px 6px;
  border-radius: 6px;
  border: 1px solid var(--line, #e6ecea);
  background: var(--paper, #ffffff);
  color: var(--ink-soft, #475569);
  font-family: inherit;
  font-size: 11px;
  cursor: pointer;
}

.agenda-kv--code {
  border-color: var(--pine-border, #cbe5dc);
  background: var(--pine-soft, #edf6f3);
  color: var(--pine-deep, #145346);
}

.agenda-kv__k {
  opacity: 0.78;
  flex-shrink: 0;
}

.agenda-kv__v {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-weight: 600;
}

.agenda-kv__copy {
  flex-shrink: 0;
  color: var(--pine, #1b6b5a);
  font-weight: 600;
  font-size: 10.5px;
}

.agenda-ddl-sec {
  display: flex;
  flex-direction: column;
  gap: 5px;
  padding-top: 6px;
  border-top: 1px dashed var(--line, #e6ecea);
}

.agenda-ddl-sec__label {
  font-size: 11px;
  font-weight: 600;
  color: var(--muted, #64748b);
}

.agenda-ddl-row {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 5px 7px;
  border-radius: 9px;
  border: 1px solid #f4dca6;
  background: #fffdf5;
  transition: border-color 140ms ease, background-color 140ms ease;
}

.agenda-ddl-row:hover,
.agenda-ddl-row.is-active {
  background: #fffbeb;
  border-color: #d99b26;
}

.agenda-check--ddl {
  margin-top: 0;
  width: 18px;
  height: 18px;
  border-color: #e6c478;
}

.agenda-check--ddl:hover:not(:disabled) {
  border-color: #b45309;
  background: #fef3c7;
  color: #b45309;
}

.agenda-ddl-item {
  display: flex;
  align-items: center;
  gap: 5px;
  flex: 1;
  min-width: 0;
  padding: 1px 0;
  border: 0;
  background: transparent;
  color: var(--warn, #b45309);
  font-family: inherit;
  font-size: 12px;
  text-align: left;
  cursor: pointer;
}

.agenda-ddl-detail {
  flex-shrink: 0;
  padding: 2px 6px;
  border: 1px solid #f2d590;
  border-radius: 6px;
  background: #ffffff;
  color: #b45309;
  font-family: inherit;
  font-size: 11px;
  font-weight: 500;
  cursor: pointer;
}

.agenda-ddl-detail:hover {
  background: #fef3c7;
}

.agenda-multi-item {
  display: flex;
  align-items: center;
  gap: 6px;
  width: 100%;
  padding: 6px 8px;
  border-radius: 8px;
  border: 1px solid var(--pine-border, #cbe5dc);
  background: var(--pine-soft, #edf6f3);
  color: var(--pine-deep, #145346);
  font-family: inherit;
  font-size: 12px;
  text-align: left;
  cursor: pointer;
}

.agenda-multi-tag {
  flex-shrink: 0;
  font-size: 10px;
  font-weight: 700;
}

.agenda-ddl-tag {
  flex-shrink: 0;
  font-size: 11px;
  color: #d99b26;
}

.agenda-ddl-title {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-weight: 500;
}

.agenda-ddl-time {
  flex-shrink: 0;
  font-size: 11px;
}

.agenda-empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  text-align: center;
  padding: 26px 12px 18px;
}

.agenda-empty__ico {
  width: 40px;
  height: 40px;
  border-radius: 12px;
  background: var(--pine-soft, #edf6f3);
  color: var(--pine, #1b6b5a);
  display: flex;
  align-items: center;
  justify-content: center;
  margin-bottom: 10px;
}

.agenda-empty__ico svg {
  width: 20px;
  height: 20px;
}

.agenda-empty__title {
  margin: 0;
  font-size: 13.5px;
  font-weight: 600;
  color: var(--ink, #1e293b);
}

.agenda-empty__sub {
  margin: 5px 0 12px;
  font-size: 12px;
  line-height: 1.55;
  color: var(--muted, #64748b);
}

.agenda-empty__actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: center;
  gap: 8px;
}

.agenda-empty__cta {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  padding: 6px 13px;
  border-radius: 9px;
  border: 1px solid var(--pine-border, #cbe5dc);
  background: var(--pine-soft, #edf6f3);
  color: var(--pine, #1b6b5a);
  font-size: 12.5px;
  font-weight: 600;
  transition: background-color 120ms ease, color 120ms ease;
}

.agenda-empty__cta:hover {
  background: var(--pine, #1b6b5a);
  color: #ffffff;
}

.agenda-empty__cta--sub {
  border-color: var(--line, #e6ecea);
  background: var(--surface, #f8fafb);
  color: var(--ink-soft, #475569);
}

.agenda-empty__cta--sub:hover {
  border-color: var(--pine-border, #cbe5dc);
  background: var(--pine-soft, #edf6f3);
  color: var(--pine, #1b6b5a);
}

@media (max-width: 1024px) {
  .day-side {
    width: 100%;
    display: grid;
    grid-template-columns: 300px 1fr;
    align-items: start;
  }

  .side-card--agenda {
    max-height: none;
  }
}

@media (max-width: 720px) {
  .day-side {
    grid-template-columns: 1fr;
  }
}
</style>
