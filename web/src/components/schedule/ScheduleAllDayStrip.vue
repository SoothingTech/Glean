<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import {
  ACTIVE_END_HOUR,
  ACTIVE_START_HOUR,
  clampNumber,
  dayKey,
} from '@/utils/scheduleDates'
import {
  getCategoryPalette,
  type AllDayEntry,
  type DeadlineMarker,
} from '@/utils/scheduleMeta'

export type { AllDayEntry, DeadlineMarker }

const props = defineProps<{
  days: Date[]
  /** 真正的跨天 / 无时刻全天事项 */
  multiDayByDay: Record<string, AllDayEntry[]>
  /** 带具体时刻的 DDL 列表（顶部只汇总为一颗紧凑计数胶囊，点击展开并定位） */
  deadlinesByDay: Record<string, DeadlineMarker[]>
}>()

const emit = defineEmits<{
  selectMultiDay: [entry: AllDayEntry, event: MouseEvent]
  jumpDeadline: [marker: DeadlineMarker]
}>()

const expandedMulti = ref(false)
const COLLAPSE_LIMIT = 2

// 稳定的点击展开/收起浮层状态（脱离 el-popover，彻底杜绝闪退与轮询重置）
const openDayKey = ref<string | null>(null)
const triggerEl = ref<HTMLElement | null>(null)
const dropRef = ref<HTMLElement | null>(null)
const dropPos = ref({ top: 0, left: 0 })

const hasAnyContent = computed(() =>
  props.days.some((d) => {
    const k = dayKey(d)
    return (props.multiDayByDay[k]?.length ?? 0) > 0 || (props.deadlinesByDay[k]?.length ?? 0) > 0
  }),
)

const hasMultiOverflow = computed(() =>
  props.days.some((d) => (props.multiDayByDay[dayKey(d)]?.length ?? 0) > COLLAPSE_LIMIT),
)

const openDay = computed<Date | null>(() => {
  if (!openDayKey.value) return null
  return props.days.find((d) => dayKey(d) === openDayKey.value) ?? null
})

const openDeadlines = computed<DeadlineMarker[]>(() => {
  if (!openDayKey.value) return []
  return props.deadlinesByDay[openDayKey.value] ?? []
})

function multiEntries(day: Date): AllDayEntry[] {
  const list = props.multiDayByDay[dayKey(day)] ?? []
  return expandedMulti.value ? list : list.slice(0, COLLAPSE_LIMIT)
}

function hiddenMultiCount(day: Date): number {
  const list = props.multiDayByDay[dayKey(day)] ?? []
  return expandedMulti.value ? 0 : Math.max(0, list.length - COLLAPSE_LIMIT)
}

function dayDeadlines(day: Date): DeadlineMarker[] {
  return props.deadlinesByDay[dayKey(day)] ?? []
}

function offHoursBadge(marker: DeadlineMarker): string {
  if (marker.minutes < ACTIVE_START_HOUR * 60) return '清晨'
  if (marker.minutes > ACTIVE_END_HOUR * 60) return '夜间'
  return ''
}

function multiStyle(entry: AllDayEntry) {
  const palette = getCategoryPalette(entry.taskType, entry.taskTypeLabel)
  return {
    '--chip-bar': palette.bar,
    '--chip-bg': palette.bg,
    '--chip-border': palette.border,
    '--chip-text': palette.text,
  }
}

function closeDropdown() {
  openDayKey.value = null
  triggerEl.value = null
}

function updateDropdownPosition() {
  const anchor = triggerEl.value
  if (!anchor || !openDayKey.value) return
  const r = anchor.getBoundingClientRect()
  const dropW = dropRef.value?.offsetWidth || 292
  const dropH = dropRef.value?.offsetHeight || 200
  const margin = 12
  const left = clampNumber(r.left, margin, Math.max(margin, window.innerWidth - dropW - margin))
  let top = r.bottom + 6
  if (top + dropH > window.innerHeight - margin) {
    top = Math.max(margin, r.top - dropH - 6)
  }
  dropPos.value = { top: Math.round(top), left: Math.round(left) }
}

async function toggleDropdown(day: Date, event: MouseEvent) {
  event.stopPropagation()
  const key = dayKey(day)
  if (openDayKey.value === key) {
    closeDropdown()
    return
  }
  openDayKey.value = key
  triggerEl.value = event.currentTarget as HTMLElement | null
  await nextTick()
  updateDropdownPosition()
}

function handlePickDeadline(marker: DeadlineMarker) {
  closeDropdown()
  emit('jumpDeadline', marker)
}

function onOutsidePointerDown(event: PointerEvent) {
  if (!openDayKey.value) return
  const target = event.target as HTMLElement | null
  if (!target) return
  if (dropRef.value?.contains(target)) return
  if (triggerEl.value?.contains(target)) return
  // 点击其他日期的截止胶囊时，交由其自身 click.stop 直接切换，不提前关闭造成闪烁
  if (target.closest('.ddl-count-pill')) return
  closeDropdown()
}

function onKeyDown(event: KeyboardEvent) {
  if (event.key === 'Escape' && openDayKey.value) {
    closeDropdown()
  }
}

// 仅当正在查看的日期切出当前视图范围或该日已无截止项时才自动收起；30 秒后台轮询刷新不重置展开态
watch(
  () => [openDay.value !== null, openDeadlines.value.length],
  ([hasDay, count]) => {
    if (openDayKey.value && (!hasDay || count === 0)) {
      closeDropdown()
    }
  },
)

onMounted(() => {
  document.addEventListener('pointerdown', onOutsidePointerDown, true)
  window.addEventListener('keydown', onKeyDown)
  window.addEventListener('resize', updateDropdownPosition)
})

onBeforeUnmount(() => {
  document.removeEventListener('pointerdown', onOutsidePointerDown, true)
  window.removeEventListener('keydown', onKeyDown)
  window.removeEventListener('resize', updateDropdownPosition)
})
</script>

<template>
  <div v-if="hasAnyContent" class="allday">
    <div class="allday__gutter">
      <span class="allday__label">全天/截止</span>
      <button
        v-if="hasMultiOverflow"
        type="button"
        class="allday__toggle"
        @click="expandedMulti = !expandedMulti"
      >
        {{ expandedMulti ? '收起' : '展开' }}
      </button>
    </div>

    <div
      class="allday__cols"
      :style="{ gridTemplateColumns: `repeat(${days.length}, minmax(0, 1fr))` }"
    >
      <div v-for="day in days" :key="dayKey(day)" class="allday__cell">
        <!-- 1. 带具体时刻的 DDL 汇总计数胶囊（稳定点击展开/收起，不因悬停或轮询闪退） -->
        <button
          v-if="dayDeadlines(day).length > 0"
          type="button"
          class="ddl-count-pill"
          :class="{ 'is-open': openDayKey === dayKey(day) }"
          :aria-expanded="openDayKey === dayKey(day)"
          :title="`点击查看 ${day.getMonth() + 1}月${day.getDate()}日 全部 ${dayDeadlines(day).length} 项截止`"
          @click.stop="toggleDropdown(day, $event)"
        >
          <span class="ddl-count-pill__flag" aria-hidden="true">⚑</span>
          <span>{{ dayDeadlines(day).length }} 项截止</span>
          <span class="ddl-count-pill__chev" :class="{ 'is-open': openDayKey === dayKey(day) }" aria-hidden="true">▾</span>
        </button>

        <!-- 2. 真正的跨天 / 纯全天事项 -->
        <button
          v-for="entry in multiEntries(day)"
          :key="entry.id"
          type="button"
          class="allday__chip"
          :style="multiStyle(entry)"
          :title="`${entry.title} · ${entry.timeLabel}`"
          @click="emit('selectMultiDay', entry, $event)"
        >
          <span class="allday__tag">跨天</span>
          <span class="allday__title">{{ entry.title }}</span>
          <span class="allday__time mono">{{ entry.timeLabel }}</span>
        </button>

        <button
          v-if="hiddenMultiCount(day) > 0"
          type="button"
          class="allday__more"
          @click="expandedMulti = true"
        >
          +{{ hiddenMultiCount(day) }} 项
        </button>
      </div>
    </div>

    <!-- 独立挂载的截止清单下拉浮层 -->
    <Teleport to="body">
      <div
        v-if="openDay && openDeadlines.length > 0"
        ref="dropRef"
        class="ddl-drop-panel"
        :style="{ top: `${dropPos.top}px`, left: `${dropPos.left}px` }"
        role="menu"
        @pointerdown.stop
      >
        <header class="ddl-drop__head">
          <span>
            {{ openDay.getMonth() + 1 }}月{{ openDay.getDate() }}日 · {{ openDeadlines.length }} 项截止
          </span>
          <span class="ddl-drop__tip">点击定位</span>
        </header>
        <ul class="ddl-drop__list">
          <li v-for="marker in openDeadlines" :key="marker.id">
            <button
              type="button"
              class="ddl-drop__item"
              @click.stop="handlePickDeadline(marker)"
            >
              <span class="ddl-drop__flag" aria-hidden="true">⚑</span>
              <span class="ddl-drop__time mono">{{ marker.timeLabel }}</span>
              <span class="ddl-drop__title">{{ marker.title }}</span>
              <span v-if="offHoursBadge(marker)" class="ddl-drop__band">
                {{ offHoursBadge(marker) }}
              </span>
            </button>
          </li>
        </ul>
      </div>
    </Teleport>
  </div>
</template>

<style scoped>
.allday {
  display: grid;
  grid-template-columns: 64px minmax(0, 1fr);
  border-bottom: 1px solid var(--line, #e6ecea);
  background: #fafcfb;
  padding-right: 6px;
}

.allday__gutter {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 2px;
  padding: 5px 4px;
  font-size: 10.5px;
  color: var(--muted, #64748b);
  border-right: 1px solid var(--line, #e6ecea);
  text-align: center;
  line-height: 1.25;
}

.allday__label {
  white-space: nowrap;
  letter-spacing: -0.02em;
}

.allday__toggle {
  border: 0;
  background: transparent;
  padding: 0;
  font-size: 10.5px;
  color: var(--pine, #1b6b5a);
  cursor: pointer;
}

.allday__cols {
  display: grid;
}

.allday__cell {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  justify-content: center;
  gap: 4px;
  padding: 5px 6px;
  min-width: 0;
  min-height: 32px;
  border-left: 1px solid var(--line, #e6ecea);
}

.allday__cell:first-child {
  border-left: 0;
}

.ddl-count-pill {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  max-width: 100%;
  padding: 2px 9px;
  border-radius: 999px;
  border: 1px solid #f2d590;
  background: #fffbeb;
  color: #b45309;
  font-family: inherit;
  font-size: 11.5px;
  font-weight: 600;
  line-height: 1.45;
  white-space: nowrap;
  cursor: pointer;
  transition: background-color 120ms ease, border-color 120ms ease, box-shadow 120ms ease;
}

.ddl-count-pill:hover,
.ddl-count-pill.is-open {
  background: #fef3c7;
  border-color: #d99b26;
  box-shadow: 0 2px 6px rgba(180, 83, 9, 0.12);
}

.ddl-count-pill__flag {
  font-size: 11px;
  line-height: 1;
}

.ddl-count-pill__chev {
  font-size: 10px;
  line-height: 1;
  opacity: 0.78;
  transition: transform 140ms ease;
}

.ddl-count-pill__chev.is-open {
  transform: rotate(180deg);
}

.ddl-drop-panel {
  position: fixed;
  z-index: 2045;
  width: 292px;
  max-width: calc(100vw - 24px);
  padding: 10px 12px;
  border-radius: 12px;
  border: 1px solid var(--line-strong, #d5dfdc);
  background: var(--paper, #ffffff);
  box-shadow: 0 16px 36px rgba(15, 35, 30, 0.14), 0 2px 8px rgba(15, 35, 30, 0.06);
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.ddl-drop__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding-bottom: 6px;
  border-bottom: 1px solid var(--line, #e6ecea);
  font-size: 12px;
  font-weight: 600;
  color: var(--ink, #1e293b);
}

.ddl-drop__tip {
  font-size: 11px;
  font-weight: 500;
  color: var(--muted, #64748b);
}

.ddl-drop__list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 4px;
  max-height: 240px;
  overflow-y: auto;
}

.ddl-drop__item {
  display: flex;
  align-items: center;
  gap: 6px;
  width: 100%;
  padding: 6px 8px;
  border: 1px solid transparent;
  border-radius: 8px;
  background: var(--surface, #f8fafb);
  color: var(--ink, #1e293b);
  font-family: inherit;
  font-size: 12px;
  text-align: left;
  cursor: pointer;
  transition: background-color 120ms ease, border-color 120ms ease;
}

.ddl-drop__item:hover {
  background: #fffbeb;
  border-color: #f2d590;
}

.ddl-drop__flag {
  color: #d99b26;
  font-size: 11px;
  flex-shrink: 0;
}

.ddl-drop__time {
  flex-shrink: 0;
  font-size: 11.5px;
  font-weight: 600;
  color: #b45309;
  font-variant-numeric: tabular-nums;
}

.ddl-drop__title {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-weight: 500;
}

.ddl-drop__band {
  flex-shrink: 0;
  padding: 0.5px 5px;
  border-radius: 999px;
  background: var(--neutral-soft, #f1f5f9);
  color: var(--muted, #64748b);
  font-size: 10px;
  font-weight: 500;
}

.allday__chip {
  display: flex;
  align-items: center;
  gap: 4px;
  width: 100%;
  min-width: 0;
  padding: 3px 6px;
  border-radius: 6px;
  border: 1px solid var(--chip-border);
  border-left: 3px solid var(--chip-bar);
  background: var(--chip-bg);
  color: var(--chip-text);
  font-family: inherit;
  font-size: 11.5px;
  text-align: left;
  cursor: pointer;
  transition: filter 120ms ease;
}

.allday__chip:hover {
  filter: brightness(0.97);
}

.allday__tag {
  flex-shrink: 0;
  font-size: 10px;
  font-weight: 700;
  opacity: 0.85;
}

.allday__title {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-weight: 500;
}

.allday__time {
  flex-shrink: 0;
  font-size: 10.5px;
  opacity: 0.8;
}

.allday__more {
  align-self: flex-start;
  border: 0;
  background: transparent;
  padding: 1px 4px;
  font-size: 11px;
  font-weight: 500;
  color: var(--muted, #64748b);
  cursor: pointer;
}

.allday__more:hover {
  color: var(--pine, #1b6b5a);
}
</style>
