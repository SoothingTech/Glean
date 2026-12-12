<script setup lang="ts">
import { ref, watch } from 'vue'
import type { InboxItem, TaskPatchBody } from '@/types/api'
import { detectTaskForm, formatShortTime, type TaskFormKind } from '@/utils/inboxLabels'

const props = defineProps<{
  item: InboxItem
  saving: boolean
}>()

const emit = defineEmits<{
  save: [patch: TaskPatchBody]
}>()

const mode = ref<'SCHEDULE' | 'DEADLINE'>('DEADLINE')
const startDate = ref<Date | null>(null)
const endDate = ref<Date | null>(null)
const deadlineDate = ref<Date | null>(null)
const showCustom = ref(false)

function parseDate(raw: string | null | undefined): Date | null {
  if (!raw) return null
  const d = new Date(raw)
  return Number.isNaN(d.getTime()) ? null : d
}

function toOffsetIso(date: Date): string {
  const pad = (n: number) => String(n).padStart(2, '0')
  const offsetMin = -date.getTimezoneOffset()
  const sign = offsetMin >= 0 ? '+' : '-'
  const abs = Math.abs(offsetMin)
  const oh = pad(Math.floor(abs / 60))
  const om = pad(abs % 60)
  return (
    `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}` +
    `T${pad(date.getHours())}:${pad(date.getMinutes())}:00${sign}${oh}:${om}`
  )
}

function syncFromProps() {
  const kind: TaskFormKind = detectTaskForm(props.item)
  mode.value = kind === 'SCHEDULE' ? 'SCHEDULE' : 'DEADLINE'
  startDate.value = parseDate(props.item.windowStart)
  endDate.value = parseDate(props.item.windowEnd)
  deadlineDate.value = parseDate(props.item.deadline)
}

watch(
  () => [props.item.windowStart, props.item.windowEnd, props.item.deadline, props.item.version],
  syncFromProps,
  { immediate: true },
)

function switchMode(next: 'SCHEDULE' | 'DEADLINE') {
  if (props.saving || mode.value === next) return
  mode.value = next
  if (next === 'DEADLINE') {
    const target = deadlineDate.value ?? endDate.value ?? startDate.value
    if (target) {
      deadlineDate.value = target
      emit('save', {
        deadline: toOffsetIso(target),
        clear: ['windowStart', 'windowEnd'],
      })
    } else {
      showCustom.value = true
    }
  } else {
    const baseStart = startDate.value ?? deadlineDate.value
    if (baseStart) {
      const baseEnd =
        endDate.value && endDate.value > baseStart
          ? endDate.value
          : new Date(baseStart.getTime() + 30 * 60_000)
      startDate.value = baseStart
      endDate.value = baseEnd
      emit('save', {
        windowStart: toOffsetIso(baseStart),
        windowEnd: toOffsetIso(baseEnd),
        clear: ['deadline'],
      })
    } else {
      showCustom.value = true
    }
  }
}

function applyTonight() {
  const d = new Date()
  d.setHours(23, 59, 0, 0)
  mode.value = 'DEADLINE'
  deadlineDate.value = d
  emit('save', {
    deadline: toOffsetIso(d),
    clear: ['windowStart', 'windowEnd'],
  })
}

function applyTomorrowEvening() {
  const d = new Date()
  d.setDate(d.getDate() + 1)
  d.setHours(18, 0, 0, 0)
  mode.value = 'DEADLINE'
  deadlineDate.value = d
  emit('save', {
    deadline: toOffsetIso(d),
    clear: ['windowStart', 'windowEnd'],
  })
}

function applyAllDay() {
  const base = startDate.value ?? deadlineDate.value ?? new Date()
  const s = new Date(base.getFullYear(), base.getMonth(), base.getDate(), 9, 0, 0, 0)
  const e = new Date(base.getFullYear(), base.getMonth(), base.getDate(), 21, 0, 0, 0)
  mode.value = 'SCHEDULE'
  startDate.value = s
  endDate.value = e
  emit('save', {
    windowStart: toOffsetIso(s),
    windowEnd: toOffsetIso(e),
    clear: ['deadline'],
  })
}

function saveCustomDeadline(val: Date | null) {
  if (!val) return
  deadlineDate.value = val
  emit('save', {
    deadline: toOffsetIso(val),
    clear: ['windowStart', 'windowEnd'],
  })
}

function saveCustomWindow() {
  if (!startDate.value) return
  let end = endDate.value
  if (!end || end <= startDate.value) {
    end = new Date(startDate.value.getTime() + 30 * 60_000)
    endDate.value = end
  }
  emit('save', {
    windowStart: toOffsetIso(startDate.value),
    windowEnd: toOffsetIso(end),
    clear: ['deadline'],
  })
}
</script>

<template>
  <div class="time-fix">
    <div class="time-fix__top">
      <div class="time-fix__current">
        <template v-if="mode === 'DEADLINE' && item.deadline">
          <span>截止：<strong>{{ formatShortTime(item.deadline) }}</strong></span>
        </template>
        <template v-else-if="mode === 'SCHEDULE' && (item.windowStart || item.windowEnd)">
          <span>
            时段：
            <strong>
              {{ formatShortTime(item.windowStart) || '未定' }} – {{ formatShortTime(item.windowEnd) || '未定' }}
            </strong>
          </span>
        </template>
        <span v-else class="time-fix__empty">未识别到时间，请选择快捷时间或自定义</span>
      </div>

      <div class="time-fix__mode" role="group" aria-label="事项形态">
        <button
          type="button"
          class="mode-btn"
          :class="{ 'is-active': mode === 'SCHEDULE' }"
          :disabled="saving"
          @click="switchMode('SCHEDULE')"
        >
          日程（占用时间段）
        </button>
        <button
          type="button"
          class="mode-btn"
          :class="{ 'is-active': mode === 'DEADLINE' }"
          :disabled="saving"
          @click="switchMode('DEADLINE')"
        >
          截止任务（仅节点提醒）
        </button>
      </div>
    </div>

    <div class="time-fix__chips">
      <button type="button" class="q-chip" :disabled="saving" @click="applyTonight">
        今晚 23:59
      </button>
      <button type="button" class="q-chip" :disabled="saving" @click="applyTomorrowEvening">
        明天 18:00
      </button>
      <button type="button" class="q-chip" :disabled="saving" @click="applyAllDay">
        设为全天
      </button>
      <button
        type="button"
        class="q-chip q-chip--ghost"
        :class="{ 'is-open': showCustom }"
        @click="showCustom = !showCustom"
      >
        {{ showCustom ? '收起自定义' : '自定义时间' }}
      </button>
    </div>

    <div v-if="showCustom" class="time-fix__custom">
      <template v-if="mode === 'DEADLINE'">
        <el-date-picker
          v-model="deadlineDate"
          type="datetime"
          size="small"
          placeholder="选择截止时间"
          format="YYYY-MM-DD HH:mm"
          :disabled="saving"
          @change="saveCustomDeadline"
        />
      </template>
      <template v-else>
        <el-date-picker
          v-model="startDate"
          type="datetime"
          size="small"
          placeholder="开始时间"
          format="YYYY-MM-DD HH:mm"
          :disabled="saving"
        />
        <span class="time-fix__sep">至</span>
        <el-date-picker
          v-model="endDate"
          type="datetime"
          size="small"
          placeholder="结束时间"
          format="YYYY-MM-DD HH:mm"
          :disabled="saving"
        />
        <el-button
          size="small"
          type="primary"
          plain
          :disabled="!startDate"
          :loading="saving"
          @click="saveCustomWindow"
        >
          应用
        </el-button>
      </template>
    </div>
  </div>
</template>

<style scoped>
.time-fix {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.time-fix__top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
}

.time-fix__current {
  font-size: 13px;
  color: var(--ink, #1e293b);
}

.time-fix__empty {
  color: var(--subtle, #94a3b8);
}

.time-fix__mode {
  display: inline-flex;
  padding: 2px;
  border-radius: 8px;
  background: var(--neutral-soft, #f1f5f9);
  border: 1px solid var(--line, #e6ecea);
}

.mode-btn {
  border: none;
  background: transparent;
  padding: 3px 9px;
  border-radius: 6px;
  font-size: 11.5px;
  font-family: inherit;
  color: var(--muted, #64748b);
  cursor: pointer;
  transition: background-color 0.15s ease, color 0.15s ease;
}

.mode-btn.is-active {
  background: #ffffff;
  color: var(--pine, #1b6b5a);
  font-weight: 600;
  box-shadow: 0 1px 2px rgba(15, 23, 42, 0.06);
}

.mode-btn:disabled {
  opacity: 0.6;
  cursor: wait;
}

.time-fix__chips {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.q-chip {
  height: 26px;
  padding: 0 10px;
  border-radius: 999px;
  border: 1px solid var(--pine-border, #cbe5dc);
  background: var(--pine-soft, #edf6f3);
  color: var(--pine-deep, #145346);
  font-size: 12px;
  font-family: inherit;
  cursor: pointer;
  transition: background-color 0.15s ease, border-color 0.15s ease;
}

.q-chip:hover:not(:disabled) {
  border-color: var(--pine, #1b6b5a);
  background: #dff0ea;
}

.q-chip--ghost {
  border-color: var(--line-strong, #d5dfdc);
  background: #ffffff;
  color: var(--ink-soft, #475569);
}

.q-chip--ghost:hover:not(:disabled),
.q-chip--ghost.is-open {
  border-color: var(--pine, #1b6b5a);
  color: var(--pine, #1b6b5a);
  background: #ffffff;
}

.q-chip:disabled {
  opacity: 0.6;
  cursor: wait;
}

.time-fix__custom {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  padding-top: 2px;
}

.time-fix__sep {
  font-size: 12px;
  color: var(--muted, #64748b);
}
</style>
