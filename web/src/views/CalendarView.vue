<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { exportPlansIcs, fetchPlans, movePlan, replan } from '@/api/plans'
import { notifyError } from '@/api/http'
import { ackReminder, fetchPendingReminders, snoozeReminder, type ReminderItem } from '@/api/reminders'
import type { PlanItem } from '@/types/api'

/** 展示的时间窗：09:00–21:00，每小时一格 */
const HOURS = Array.from({ length: 12 }, (_, i) => 9 + i)
const SLOT_MINUTES = 60

const plans = ref<PlanItem[]>([])
/** 通知中心：已送达待确认的提醒（重连补发，最近 7 天） */
const reminders = ref<ReminderItem[]>([])
const reminderBusy = ref<string | null>(null)
const loading = ref(false)
const busy = ref(false)
const anchor = ref(startOfDay(new Date()))
const dragging = ref<PlanItem | null>(null)

function startOfDay(date: Date): Date {
  const next = new Date(date)
  next.setHours(0, 0, 0, 0)
  return next
}

const dayLabel = computed(() =>
  new Intl.DateTimeFormat('zh-CN', { month: 'long', day: 'numeric', weekday: 'long' }).format(anchor.value),
)

const slots = computed(() =>
  HOURS.map((hour) => {
    const slotStart = new Date(anchor.value)
    slotStart.setHours(hour, 0, 0, 0)
    const slotEnd = new Date(slotStart.getTime() + SLOT_MINUTES * 60_000)
    return {
      hour,
      label: `${String(hour).padStart(2, '0')}:00`,
      start: slotStart,
      end: slotEnd,
      items: plans.value.filter((plan) => overlaps(plan, slotStart, slotEnd)),
    }
  }),
)

function overlaps(plan: PlanItem, start: Date, end: Date): boolean {
  const planStart = new Date(plan.start)
  const planEnd = new Date(plan.end)
  return planStart < end && planEnd > start
}

function formatTime(value: string): string {
  const date = new Date(value)
  return Number.isNaN(date.getTime())
    ? value
    : new Intl.DateTimeFormat('zh-CN', { hour: '2-digit', minute: '2-digit' }).format(date)
}

async function load() {
  loading.value = true
  try {
    const from = new Date(anchor.value)
    const to = new Date(anchor.value)
    to.setDate(to.getDate() + 1)
    plans.value = await fetchPlans(from.toISOString(), to.toISOString())
  } catch (error) {
    notifyError(error)
  } finally {
    loading.value = false
  }
}

function shiftDay(delta: number) {
  const next = new Date(anchor.value)
  next.setDate(next.getDate() + delta)
  anchor.value = next
  void load()
}

/** 导出当月视图区间为 .ics（后端按当前方案生成，改期后旧版本不会重复） */
async function downloadIcs() {
  busy.value = true
  try {
    const from = new Date(anchor.value)
    const to = new Date(anchor.value)
    to.setDate(to.getDate() + 30)
    const blob = await exportPlansIcs(from.toISOString(), to.toISOString())
    const url = URL.createObjectURL(blob)
    const link = document.createElement('a')
    link.href = url
    link.download = 'plans.ics'
    document.body.appendChild(link)
    link.click()
    document.body.removeChild(link)
    URL.revokeObjectURL(url)
    ElMessage.success('已导出 .ics')
  } catch (error) {
    notifyError(error)
  } finally {
    busy.value = false
  }
}

async function runReplan() {
  busy.value = true
  try {
    await replan()
    ElMessage.success('已重新排程')
    await load()
  } catch (error) {
    notifyError(error)
  } finally {
    busy.value = false
  }
}

function onDragStart(plan: PlanItem) {
  dragging.value = plan
}

function onDragOver(event: DragEvent) {
  event.preventDefault()
}

async function onDrop(slotStart: Date) {
  const plan = dragging.value
  dragging.value = null
  if (!plan) return

  const durationMs = new Date(plan.end).getTime() - new Date(plan.start).getTime()
  const start = new Date(slotStart)
  const end = new Date(start.getTime() + Math.max(durationMs, 10 * 60_000))

  busy.value = true
  try {
    await movePlan(plan.id, plan.version, start.toISOString(), end.toISOString())
    ElMessage.success(`已改期到 ${formatTime(start.toISOString())}`)
    await load()
  } catch (error) {
    notifyError(error)
  } finally {
    busy.value = false
  }
}

let reminderSeq = 0

async function loadReminders() {
  // 递增序号：慢响应/乱序返回时丢弃旧结果，避免覆盖 ack/snooze 之后的新列表
  const seq = ++reminderSeq
  try {
    const items = await fetchPendingReminders()
    if (seq !== reminderSeq) return
    reminders.value = items
  } catch {
    // 通知中心拉取失败不该影响日程主视图，静默即可
  }
}

/** 稍后 10 分钟：服务端会取消当前提醒并按新时刻重登记 */
async function snooze(item: ReminderItem) {
  reminderBusy.value = item.id
  try {
    const until = new Date(Date.now() + 10 * 60 * 1000).toISOString()
    await snoozeReminder(item.id, until)
    ElMessage.success('10 分钟后再提醒')
    await loadReminders()
  } catch (error) {
    notifyError(error)
  } finally {
    reminderBusy.value = null
  }
}

async function ack(item: ReminderItem) {
  reminderBusy.value = item.id
  try {
    await ackReminder(item.id)
    ElMessage.success('已确认')
    await loadReminders()
  } catch (error) {
    notifyError(error)
  } finally {
    reminderBusy.value = null
  }
}

/**
 * 准实时刷新：提醒由服务端 `pollDue` 标记为 SENT，前端没有推送通道，
 * 这里每 30s 拉一次 pending，并在页面重新可见时立刻刷新。
 *
 * <p><b>为什么先轮询</b>：真正的 WS/SSE 通道需要鉴权（EventSource 不能带 header）、
 * 连接管理与重连补偿；而 `ReminderFired` 事件已经就位，后续接入时不需要改提醒主流程。
 * 见 docs/adr/0008-reminder-delivery-polling-first.md。
 */
const REMINDER_REFRESH_MS = 30_000
let reminderTimer: ReturnType<typeof setInterval> | null = null

function stopReminderTimer() {
  if (reminderTimer) {
    clearInterval(reminderTimer)
    reminderTimer = null
  }
}

function startReminderTimer() {
  stopReminderTimer()
  reminderTimer = setInterval(() => void loadReminders(), REMINDER_REFRESH_MS)
}

/**
 * 页面隐藏时停表（不要在白屏后台每 30s 打一次请求），
 * 重新可见时立刻补拉一次再重新开表——比"隐藏也在跑 + 可见再补一次"少一半请求。
 */
function onVisibilityChange() {
  if (document.visibilityState === 'visible') {
    void loadReminders()
    startReminderTimer()
  } else {
    stopReminderTimer()
  }
}

onMounted(() => {
  void load()
  void loadReminders()
  startReminderTimer()
  document.addEventListener('visibilitychange', onVisibilityChange)
})

onBeforeUnmount(() => {
  stopReminderTimer()
  document.removeEventListener('visibilitychange', onVisibilityChange)
})
</script>

<template>
  <section>
    <header class="page-head">
      <div>
        <h1 class="page-head__title">日程</h1>
        <p class="page-head__sub">按天查看已排好的安排；把卡片拖到别的时段即可改期</p>
      </div>
      <div class="page-head__extra">
        <el-button size="small" @click="shiftDay(-1)">前一天</el-button>
        <el-button size="small" @click="shiftDay(0)">今天</el-button>
        <el-button size="small" @click="shiftDay(1)">后一天</el-button>
        <el-button size="small" :loading="busy" @click="downloadIcs">导出 .ics</el-button>
        <el-button size="small" type="primary" :loading="busy" @click="runReplan">重新排程</el-button>
      </div>
    </header>

    <div class="g-card">
      <div class="g-card__head" style="margin-bottom: 12px; display: flex; align-items: center; gap: 12px">
        <h2 class="g-card__title">{{ dayLabel }}</h2>
        <el-button size="small" text :loading="loading" @click="load">刷新</el-button>
        <span class="mono" style="font-size: 12px; color: #6b7280">{{ plans.length }} 条安排</span>
      </div>

      <el-empty v-if="!loading && plans.length === 0" description="这一天还没有安排：先去收件箱确认几条任务" />

      <div v-loading="loading" class="calendar">
        <div v-for="slot in slots" :key="slot.hour" class="calendar__row">
          <div class="calendar__hour mono">{{ slot.label }}</div>
          <div class="calendar__slot" @dragover="onDragOver" @drop="onDrop(slot.start)">
            <article
              v-for="plan in slot.items"
              :key="plan.id + '@' + slot.hour"
              class="calendar__chip"
              draggable="true"
              @dragstart="onDragStart(plan)"
            >
              <span class="calendar__time mono">{{ formatTime(plan.start) }}–{{ formatTime(plan.end) }}</span>
              <span class="calendar__title">{{ plan.title ?? '未命名任务' }}</span>
              <span v-if="plan.reason" class="calendar__reason">{{ plan.reason }}</span>
            </article>
          </div>
        </div>
      </div>
    </div>

    <div class="g-card" style="margin-top: 16px">
      <div class="g-card__head" style="margin-bottom: 12px; display: flex; align-items: center; gap: 12px">
        <h2 class="g-card__title">提醒</h2>
        <el-button size="small" text :loading="loading" @click="loadReminders">刷新</el-button>
        <span class="mono" style="font-size: 12px; color: #6b7280">
          {{ reminders.length }} 条待确认
        </span>
      </div>
      <el-empty v-if="reminders.length === 0" description="没有已送达待确认的提醒" />
      <ul v-else class="reminders">
        <li v-for="item in reminders" :key="item.id" class="reminders__item">
          <div class="reminders__main">
            <span class="mono reminders__time">{{ formatTime(item.triggerAt) }}</span>
            <span class="reminders__channel">{{ item.channel === 'WS' ? '应用内提醒' : item.channel }}</span>
          </div>
          <div class="reminders__actions">
            <el-button size="small" text :loading="reminderBusy === item.id" @click="snooze(item)">
              10 分钟后
            </el-button>
            <el-button
              size="small"
              type="primary"
              plain
              :loading="reminderBusy === item.id"
              @click="ack(item)"
            >
              知道了
            </el-button>
          </div>
        </li>
      </ul>
    </div>
  </section>
</template>

<style scoped>
.reminders {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.reminders__item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 10px 12px;
  border: 1px solid #e5e7eb;
  border-radius: 10px;
}

.reminders__main {
  display: flex;
  align-items: baseline;
  gap: 10px;
}

.reminders__time {
  font-size: 12px;
  color: #6b7280;
}

.reminders__channel {
  font-size: 13px;
}

.calendar {
  display: flex;
  flex-direction: column;
}

.calendar__row {
  display: grid;
  grid-template-columns: 64px 1fr;
  min-height: 56px;
  border-top: 1px solid var(--g-line, #eef0f3);
}

.calendar__hour {
  padding: 8px 6px;
  font-size: 12px;
  color: #6b7280;
}

.calendar__slot {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  padding: 6px 8px;
  min-height: 44px;
  border-left: 1px solid var(--g-line, #eef0f3);
}

.calendar__slot:empty::after {
  content: '';
}

.calendar__chip {
  display: flex;
  flex-direction: column;
  gap: 2px;
  padding: 8px 10px;
  border-radius: 10px;
  background: #f1f5f9;
  border: 1px solid var(--g-line, #e2e8f0);
  cursor: grab;
  max-width: 320px;
}

.calendar__chip:active {
  cursor: grabbing;
}

.calendar__time {
  font-size: 11px;
  color: #64748b;
}

.calendar__title {
  font-size: 14px;
  font-weight: 600;
}

.calendar__reason {
  font-size: 11px;
  color: #64748b;
}
</style>