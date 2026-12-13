<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import {
  exportPlansIcs,
  fetchPlans,
  movePlan,
  replan,
  replanSingle,
} from '@/api/plans'
import { cancelTask, doneTask, fetchCalendarView, reopenTask, undoTask } from '@/api/views'
import { getTask } from '@/api/tasks'
import { notifyError } from '@/api/http'
import {
  ackAllReminders,
  ackReminder,
  fetchPendingReminders,
  snoozeReminder,
  type ReminderItem,
} from '@/api/reminders'
import { useClientConfigStore } from '@/stores/clientConfig'
import type {
  CalendarProjectionItem,
  MoveFeedbackSource,
  PlanItem,
  TaskDetailFull,
} from '@/types/api'
import {
  addDays,
  addMonths,
  dayKey,
  formatDragTargetLabel,
  formatHm,
  formatPeriodHeader,
  getScheduleRange,
  isSameDay,
  isToday,
  minutesOfDay,
  startOfDay,
  startOfMonth,
  startOfWeekMonday,
  toOffsetIso,
  type ScheduleViewMode,
} from '@/utils/scheduleDates'
import { type AllDayEntry, type DeadlineMarker } from '@/utils/scheduleMeta'
import { exportSchedulePdf, exportSchedulePng } from '@/utils/scheduleExport'
import ScheduleToolbar from '@/components/schedule/ScheduleToolbar.vue'
import NextUpBanner from '@/components/schedule/NextUpBanner.vue'
import ScheduleTimeGrid from '@/components/schedule/ScheduleTimeGrid.vue'
import ScheduleMonthGrid from '@/components/schedule/ScheduleMonthGrid.vue'
import ScheduleDaySidebar from '@/components/schedule/ScheduleDaySidebar.vue'
import ScheduleEventPopover, {
  type PopoverRect,
  type PopoverTaskActionTarget,
} from '@/components/schedule/ScheduleEventPopover.vue'
import ScheduleReminderPanel from '@/components/schedule/ScheduleReminderPanel.vue'
import ScheduleUndoToast, { type ScheduleUndoState } from '@/components/schedule/ScheduleUndoToast.vue'

const router = useRouter()
const clientConfig = useClientConfigStore()

/** 默认周视图（周一至周日） */
const viewMode = ref<ScheduleViewMode>('week')
const anchor = ref<Date>(startOfDay(new Date()))
const plans = ref<PlanItem[]>([])
const calendarItems = ref<CalendarProjectionItem[]>([])
const loading = ref(false)
const exporting = ref(false)

/** 详情浮层状态与任务详情缓存（支持排程日程与纯截止事项） */
const selectedPlan = ref<PlanItem | null>(null)
const selectedDeadline = ref<DeadlineMarker | null>(null)
const popoverRect = ref<PopoverRect | null>(null)
const detailLoading = ref(false)
const actionBusy = ref(false)
const detailCache = ref<Record<string, TaskDetailFull>>({})

/** 高亮定位动画状态（排程卡片 & 时间线 DDL 旗标各自独立脉冲） */
const highlightedPlanId = ref<string | null>(null)
let highlightTimer: ReturnType<typeof setTimeout> | null = null
const highlightedDeadlineId = ref<string | null>(null)
let highlightDeadlineTimer: ReturnType<typeof setTimeout> | null = null

const timeGridRef = ref<InstanceType<typeof ScheduleTimeGrid> | null>(null)

/** 提醒中心（默认收起，顶栏铃铛展示未读角标，点击后展开） */
const reminders = ref<ReminderItem[]>([])
const reminderOpen = ref(false)
const reminderLoading = ref(false)
const reminderBusyId = ref<string | null>(null)
const ackAllBusy = ref(false)

/** 30 分钟内即将开始的临近日程（独立拉取，浏览其他周/月时依然准确提示） */
const upcomingPlans = ref<PlanItem[]>([])
const dismissedNextUpIds = ref<Set<string>>(new Set())
const nowMs = ref(Date.now())

/** 日视图迷你月历的当月日程圆点缓存 */
const miniCalendarMonth = ref<Date>(startOfMonth(new Date()))
const miniMonthMarks = ref<Set<string>>(new Set())

/** 5 秒撤销提示条（同时支持拖拽改期撤销与任务操作撤销） */
const undoState = ref<ScheduleUndoState | null>(null)
let undoAction: (() => Promise<void>) | null = null
let undoTimer: ReturnType<typeof setTimeout> | null = null

const scheduleRange = computed(() => getScheduleRange(viewMode.value, anchor.value))
const periodHeader = computed(() => formatPeriodHeader(viewMode.value, anchor.value))
const canExportIcs = computed(() => clientConfig.enabled('icsExport'))

const activeDayDeadlines = computed<DeadlineMarker[]>(() => {
  return deadlinesByDay.value[dayKey(anchor.value)] ?? []
})

const activeDayMultiEntries = computed<AllDayEntry[]>(() => {
  return multiDayByDay.value[dayKey(anchor.value)] ?? []
})

/** 顶栏轻量统计胶囊，如「本周 3 项安排 · 1 项截止」 */
const periodSummaryText = computed(() => {
  const now = new Date()
  let scopeLabel = '当期'
  if (viewMode.value === 'day') {
    scopeLabel = isToday(anchor.value) ? '今日' : '当日'
  } else if (viewMode.value === 'week') {
    scopeLabel = isSameDay(startOfWeekMonday(anchor.value), startOfWeekMonday(now)) ? '本周' : '当周'
  } else {
    scopeLabel =
      anchor.value.getFullYear() === now.getFullYear() &&
      anchor.value.getMonth() === now.getMonth()
        ? '本月'
        : '当月'
  }

  const planCount = plans.value.length
  const uniqueDdlTaskIds = new Set<string>()
  for (const markers of Object.values(deadlinesByDay.value)) {
    for (const m of markers) uniqueDdlTaskIds.add(m.taskId)
  }
  const ddlCount = uniqueDdlTaskIds.size

  if (planCount === 0 && ddlCount === 0) return `${scopeLabel} 暂无安排`
  if (ddlCount === 0) return `${scopeLabel} ${planCount} 项安排`
  if (planCount === 0) return `${scopeLabel} ${ddlCount} 项截止`
  return `${scopeLabel} ${planCount} 项安排 · ${ddlCount} 项截止`
})

/** 合并当月后台标记与当前视图实时状态，让迷你月历圆点在操作后立即响应 */
const effectiveMiniMarks = computed<Set<string>>(() => {
  const keys = new Set(miniMonthMarks.value)
  const currentKey = dayKey(anchor.value)
  if (viewMode.value === 'day') {
    if (
      plans.value.length > 0 ||
      activeDayDeadlines.value.length > 0 ||
      activeDayMultiEntries.value.length > 0
    ) {
      keys.add(currentKey)
    } else {
      keys.delete(currentKey)
    }
  }
  return keys
})

const activeTaskDetail = computed<TaskDetailFull | null>(() => {
  const id = selectedPlan.value?.taskId ?? selectedDeadline.value?.taskId
  return id ? (detailCache.value[id] ?? null) : null
})

/** 最近 30 分钟内即将开始的日程（含刚开场 5 分钟内），供顶部 NextUpBanner 展示 */
const nextUpPlan = computed<PlanItem | null>(() => {
  const now = nowMs.value
  const windowEnd = now + 30 * 60_000
  const windowStart = now - 5 * 60_000
  const merged = new Map<string, PlanItem>()
  for (const p of upcomingPlans.value) merged.set(p.id, p)
  for (const p of plans.value) merged.set(p.id, p)

  const candidates = Array.from(merged.values())
    .filter((p) => {
      if (dismissedNextUpIds.value.has(p.id)) return false
      const s = new Date(p.start).getTime()
      const e = new Date(p.end).getTime()
      if (Number.isNaN(s) || Number.isNaN(e)) return false
      return s <= windowEnd && s >= windowStart && e > now
    })
    .sort((a, b) => new Date(a.start).getTime() - new Date(b.start).getTime())

  return candidates[0] ?? null
})

/**
 * 拆分为两类独立投影：
 * 1. deadlinesByDay：所有带具体时刻的截止红线（下沉到时间轴虚线+旗标，顶部仅汇总为「⚑ N 项截止」胶囊）
 * 2. multiDayByDay：真正的跨天 / 纯全天事项（仍展示于顶部全天条）
 */
const deadlinesByDay = computed<Record<string, DeadlineMarker[]>>(() => {
  const map: Record<string, DeadlineMarker[]> = {}
  const rangeDayKeys = new Set(scheduleRange.value.days.map((d) => dayKey(d)))
  const seen = new Set<string>()

  const push = (marker: DeadlineMarker) => {
    if (!rangeDayKeys.has(marker.dayKey)) return
    const dedupe = `${marker.dayKey}:${marker.taskId}`
    if (seen.has(dedupe)) return
    seen.add(dedupe)
    if (!map[marker.dayKey]) map[marker.dayKey] = []
    map[marker.dayKey].push(marker)
  }

  const planByTaskId = new Map<string, PlanItem>()
  for (const p of plans.value) {
    planByTaskId.set(p.taskId, p)
  }

  // 1. 已排程方案的关联截止时刻（含同日截止，如 14:45 排程紧贴 15:00 截止）
  for (const plan of plans.value) {
    if (!plan.deadline) continue
    const ddl = new Date(plan.deadline)
    if (Number.isNaN(ddl.getTime())) continue
    push({
      id: `ddl-${plan.taskId}-${dayKey(ddl)}`,
      taskId: plan.taskId,
      planId: plan.id,
      title: plan.title?.trim() || '未命名日程',
      deadlineIso: plan.deadline,
      dayKey: dayKey(ddl),
      minutes: Math.floor(minutesOfDay(ddl)),
      timeLabel: formatHm(ddl),
      taskType: plan.taskType,
      taskTypeLabel: plan.taskTypeLabel,
      taskStatus: plan.taskStatus,
      taskVersion: plan.taskVersion,
      place: plan.place,
      sourceSnippet: plan.sourceSnippet,
      reason: plan.reason,
    })
  }

  // 2. 日历投影中已确认/已排程的截止任务（补齐尚未排入时间段的纯截止任务）
  for (const item of calendarItems.value) {
    if (item.status !== 'CONFIRMED' && item.status !== 'SCHEDULED') continue
    if (!item.deadline) continue
    const ddl = new Date(item.deadline)
    if (Number.isNaN(ddl.getTime())) continue
    const linked = planByTaskId.get(item.taskId)
    push({
      id: `ddl-${item.taskId}-${dayKey(ddl)}`,
      taskId: item.taskId,
      planId: linked?.id ?? null,
      title: item.title?.trim() || '未命名截止事项',
      deadlineIso: item.deadline,
      dayKey: dayKey(ddl),
      minutes: Math.floor(minutesOfDay(ddl)),
      timeLabel: formatHm(ddl),
      taskType: linked?.taskType ?? item.type,
      taskTypeLabel: linked?.taskTypeLabel ?? null,
      taskStatus: item.status,
      taskVersion: linked?.taskVersion ?? null,
      place: linked?.place ?? null,
      sourceSnippet: linked?.sourceSnippet ?? null,
      reason: linked?.reason ?? item.reason,
    })
  }

  for (const list of Object.values(map)) {
    list.sort((a, b) => a.minutes - b.minutes)
  }
  return map
})

const multiDayByDay = computed<Record<string, AllDayEntry[]>>(() => {
  const map: Record<string, AllDayEntry[]> = {}
  const rangeDayKeys = new Set(scheduleRange.value.days.map((d) => dayKey(d)))
  const seen = new Set<string>()
  const planByTaskId = new Map<string, PlanItem>()
  for (const p of plans.value) planByTaskId.set(p.taskId, p)

  for (const item of calendarItems.value) {
    if (item.status !== 'CONFIRMED' && item.status !== 'SCHEDULED') continue
    const s = new Date(item.start)
    const e = new Date(item.end)
    if (Number.isNaN(s.getTime()) || Number.isNaN(e.getTime())) continue
    if (isSameDay(s, e) || e.getTime() - s.getTime() < 12 * 3600_000) continue

    const linkedPlan = planByTaskId.get(item.taskId)
    for (const day of scheduleRange.value.days) {
      const k = dayKey(day)
      if (!rangeDayKeys.has(k)) continue
      const dStart = startOfDay(day)
      const dEnd = addDays(dStart, 1)
      if (s < dEnd && e > dStart) {
        const dedupe = `${k}:${item.taskId}`
        if (seen.has(dedupe)) continue
        seen.add(dedupe)
        if (!map[k]) map[k] = []
        map[k].push({
          id: `multi-${item.taskId}-${k}`,
          taskId: item.taskId,
          planId: linkedPlan?.id ?? null,
          title: item.title,
          kind: 'multiday',
          timeLabel: `${formatHm(s)}起`,
          taskType: item.type,
        })
      }
    }
  }
  return map
})

function clearUndo() {
  if (undoTimer) {
    clearTimeout(undoTimer)
    undoTimer = null
  }
  undoState.value = null
  undoAction = null
}

function showUndo(
  message: string,
  handler: (() => Promise<void>) | null,
  options?: { durationMs?: number; undoLabel?: string },
) {
  clearUndo()
  const durationMs = options?.durationMs ?? 5000
  undoAction = handler
  undoState.value = {
    key: `${Date.now()}-${Math.random()}`,
    message,
    undoing: false,
    canUndo: Boolean(handler),
    undoLabel: options?.undoLabel,
    durationMs,
  }
  undoTimer = setTimeout(() => {
    undoState.value = null
    undoAction = null
    undoTimer = null
  }, durationMs)
}

async function runUndo() {
  if (!undoState.value || !undoAction || undoState.value.undoing) return
  undoState.value = { ...undoState.value, undoing: true }
  const fn = undoAction
  try {
    await fn()
    clearUndo()
  } catch (error) {
    notifyError(error)
    clearUndo()
  }
}

function flashHighlight(planId: string) {
  if (highlightTimer) clearTimeout(highlightTimer)
  highlightedPlanId.value = planId
  highlightTimer = setTimeout(() => {
    highlightedPlanId.value = null
    highlightTimer = null
  }, 2600)
}

function flashHighlightDeadline(deadlineId: string) {
  if (highlightDeadlineTimer) clearTimeout(highlightDeadlineTimer)
  highlightedDeadlineId.value = deadlineId
  highlightDeadlineTimer = setTimeout(() => {
    highlightedDeadlineId.value = null
    highlightDeadlineTimer = null
  }, 2200)
}

let loadSeq = 0
/** 记录已尝试静默纳管的历史 CONFIRMED 固定日程，确保只自愈一次不产生循环请求 */
const autoHealedScheduleTaskIds = new Set<string>()

function hasUnplannedFixedSchedule(
  planList: PlanItem[],
  calItems: CalendarProjectionItem[],
): boolean {
  if (calItems.length === 0) return false
  const plannedTaskIds = new Set(planList.map((p) => p.taskId))
  const now = Date.now()
  let foundNew = false
  for (const item of calItems) {
    if (item.status !== 'CONFIRMED' || item.deadline || plannedTaskIds.has(item.taskId)) continue
    if (autoHealedScheduleTaskIds.has(item.taskId)) continue
    const s = new Date(item.start).getTime()
    const e = new Date(item.end).getTime()
    if (Number.isNaN(s) || Number.isNaN(e) || e <= s || e <= now) continue
    if (e - s <= 4 * 3600_000) {
      autoHealedScheduleTaskIds.add(item.taskId)
      foundNew = true
    }
  }
  return foundNew
}

async function load() {
  const seq = ++loadSeq
  loading.value = true
  try {
    const fromIso = toOffsetIso(scheduleRange.value.from)
    const toIso = toOffsetIso(scheduleRange.value.to)
    let [planList, calShell] = await Promise.all([
      fetchPlans(fromIso, toIso),
      fetchCalendarView(fromIso, toIso).catch(() => null),
    ])
    if (seq !== loadSeq) return
    if (calShell && hasUnplannedFixedSchedule(planList, calShell.items)) {
      await replan(fromIso, toIso).catch(() => null)
      if (seq !== loadSeq) return
      const [healedPlans, healedCal] = await Promise.all([
        fetchPlans(fromIso, toIso),
        fetchCalendarView(fromIso, toIso).catch(() => null),
      ])
      if (seq !== loadSeq) return
      planList = healedPlans
      if (healedCal) calShell = healedCal
    }
    plans.value = planList
    calendarItems.value = calShell?.items ?? []

    if (selectedPlan.value) {
      const refreshed = planList.find(
        (p) => p.id === selectedPlan.value?.id || p.taskId === selectedPlan.value?.taskId,
      )
      if (refreshed) {
        selectedPlan.value = refreshed
      } else if (!selectedDeadline.value) {
        closePopover()
      }
    }
    if (selectedDeadline.value) {
      const exists = Object.values(deadlinesByDay.value).some((list) =>
        list.some((m) => m.taskId === selectedDeadline.value?.taskId),
      )
      if (!exists) closePopover()
    }
  } catch (error) {
    if (seq === loadSeq) notifyError(error)
  } finally {
    if (seq === loadSeq) loading.value = false
  }
}

let miniMarksSeq = 0

async function loadMiniCalendarMarks(monthStart: Date) {
  miniCalendarMonth.value = startOfMonth(monthStart)
  const seq = ++miniMarksSeq
  try {
    const monthRange = getScheduleRange('month', miniCalendarMonth.value)
    const fromIso = toOffsetIso(monthRange.from)
    const toIso = toOffsetIso(monthRange.to)
    const [monthPlans, monthCal] = await Promise.all([
      fetchPlans(fromIso, toIso),
      fetchCalendarView(fromIso, toIso).catch(() => null),
    ])
    if (seq !== miniMarksSeq) return
    const next = new Set<string>()
    for (const p of monthPlans) {
      const s = new Date(p.start)
      if (!Number.isNaN(s.getTime())) next.add(dayKey(s))
      if (p.deadline) {
        const d = new Date(p.deadline)
        if (!Number.isNaN(d.getTime())) next.add(dayKey(d))
      }
    }
    for (const item of monthCal?.items ?? []) {
      if (item.status !== 'CONFIRMED' && item.status !== 'SCHEDULED') continue
      if (item.deadline) {
        const d = new Date(item.deadline)
        if (!Number.isNaN(d.getTime())) next.add(dayKey(d))
      }
    }
    miniMonthMarks.value = next
  } catch {
    // 迷你月历圆点拉取失败静默降级
  }
}

function switchViewMode(mode: ScheduleViewMode) {
  if (viewMode.value === mode) return
  closePopover()
  viewMode.value = mode
  void load()
  if (mode === 'day') {
    void loadMiniCalendarMarks(anchor.value)
  }
}

function shiftRange(direction: -1 | 0 | 1) {
  closePopover()
  if (direction === 0) {
    anchor.value = startOfDay(new Date())
    void load().then(() => {
      void nextTick(() => timeGridRef.value?.scrollToDefaultActiveSlot('smooth'))
    })
    if (viewMode.value === 'day') void loadMiniCalendarMarks(anchor.value)
    return
  }
  if (viewMode.value === 'day') {
    anchor.value = addDays(anchor.value, direction)
  } else if (viewMode.value === 'week') {
    anchor.value = addDays(anchor.value, direction * 7)
  } else {
    anchor.value = addMonths(anchor.value, direction)
  }
  void load()
}

function jumpToDayView(day: Date) {
  closePopover()
  anchor.value = startOfDay(day)
  viewMode.value = 'day'
  void load()
  void loadMiniCalendarMarks(anchor.value)
}

function handleDaySidebarFocus(plan: PlanItem) {
  const start = new Date(plan.start)
  if (!Number.isNaN(start.getTime())) {
    void timeGridRef.value?.scrollToMinutes(minutesOfDay(start), 'smooth')
  }
  flashHighlight(plan.id)
}

let detailSeq = 0

async function loadTaskDetailIfNeeded(taskId: string) {
  if (!detailCache.value[taskId]) {
    const seq = ++detailSeq
    detailLoading.value = true
    try {
      const detail = await getTask(taskId)
      detailCache.value = { ...detailCache.value, [taskId]: detail }
    } catch {
      // 详情懒加载失败不阻塞浮层主信息展示
    } finally {
      if (seq === detailSeq) detailLoading.value = false
    }
  } else {
    detailLoading.value = false
  }
}

async function openPlanPopover(plan: PlanItem, rect: PopoverRect) {
  selectedPlan.value = plan
  selectedDeadline.value = null
  popoverRect.value = rect
  await loadTaskDetailIfNeeded(plan.taskId)
}

async function openDeadlinePopover(marker: DeadlineMarker, rect: PopoverRect) {
  const linkedPlan =
    (marker.planId ? plans.value.find((p) => p.id === marker.planId) : null) ??
    plans.value.find((p) => p.taskId === marker.taskId) ??
    null
  selectedPlan.value = linkedPlan
  selectedDeadline.value = marker
  popoverRect.value = rect
  await loadTaskDetailIfNeeded(marker.taskId)
}

function handleOpenDeadlineFromEvent(marker: DeadlineMarker, event: MouseEvent) {
  const el = event.currentTarget as HTMLElement | null
  const r = el?.getBoundingClientRect() ?? new DOMRect(window.innerWidth / 2, 160, 200, 28)
  void openDeadlinePopover(marker, {
    top: r.top,
    left: r.left,
    right: r.right,
    bottom: r.bottom,
    width: r.width,
    height: r.height,
  })
}

async function jumpToDeadline(marker: DeadlineMarker) {
  closePopover()
  await nextTick()
  await timeGridRef.value?.scrollToMinutes(marker.minutes, 'smooth')
  flashHighlightDeadline(marker.id)
}

function closePopover() {
  selectedPlan.value = null
  selectedDeadline.value = null
  popoverRect.value = null
}

function goToArrange() {
  closePopover()
  void router.push({ name: 'arrange' })
}

/** 统一日历定位并短暂高亮某条日程（支持跨周/月视图自动切换与滚动） */
async function focusPlanOnCalendar(targetDateIso: string, targetPlanId?: string | null, taskId?: string) {
  closePopover()
  const targetDate = new Date(targetDateIso)
  if (Number.isNaN(targetDate.getTime())) {
    if (taskId) void router.push({ name: 'task-detail', params: { id: taskId } })
    return
  }

  let needReload = false
  if (viewMode.value === 'month') {
    viewMode.value = 'week'
    needReload = true
  }
  if (targetDate < scheduleRange.value.from || targetDate >= scheduleRange.value.to) {
    anchor.value = startOfDay(targetDate)
    needReload = true
  }
  if (needReload) {
    await load()
  }

  const matched =
    (targetPlanId ? plans.value.find((p) => p.id === targetPlanId) : null) ??
    (taskId ? plans.value.find((p) => p.taskId === taskId) : null)

  await nextTick()
  const scrollDate = matched ? new Date(matched.start) : targetDate
  if (!Number.isNaN(scrollDate.getTime())) {
    void timeGridRef.value?.scrollToMinutes(minutesOfDay(scrollDate), 'smooth')
  }
  if (matched) {
    flashHighlight(matched.id)
  } else if (taskId) {
    ElMessage.info('该提醒关联的日程已调整或移出时间轴')
  }
}

function handleSelectAllDay(entry: AllDayEntry, event: MouseEvent) {
  if (entry.planId) {
    const targetPlan = plans.value.find((p) => p.id === entry.planId)
    if (targetPlan) {
      const targetEl = event.currentTarget as HTMLElement | null
      const rect = targetEl?.getBoundingClientRect()
      const start = new Date(targetPlan.start)
      if (!Number.isNaN(start.getTime())) {
        void timeGridRef.value?.scrollToMinutes(minutesOfDay(start), 'smooth')
      }
      flashHighlight(targetPlan.id)
      if (rect) {
        void openPlanPopover(targetPlan, {
          top: rect.top,
          left: rect.left,
          right: rect.right,
          bottom: rect.bottom,
          width: rect.width,
          height: rect.height,
        })
      }
      return
    }
  }
  void router.push({ name: 'task-detail', params: { id: entry.taskId } })
}

/** 拖拽/拉伸/浮层微调统一改期入口（携带隐性反馈来源并支持 5 秒撤销回滚） */
async function commitMove(
  plan: PlanItem,
  nextStartIso: string,
  nextEndIso: string,
  feedbackSource: MoveFeedbackSource = 'DRAG_MOVE',
) {
  const prevStart = plan.start
  const prevEnd = plan.end
  actionBusy.value = true
  try {
    const moved = await movePlan(plan.id, plan.version, nextStartIso, nextEndIso, feedbackSource)
    const idx = plans.value.findIndex((p) => p.id === plan.id)
    if (idx >= 0) {
      const next = [...plans.value]
      next[idx] = moved
      plans.value = next
    } else {
      plans.value = [...plans.value, moved]
    }
    if (selectedPlan.value?.id === plan.id) {
      selectedPlan.value = moved
    }
    flashHighlight(moved.id)

    const label = formatDragTargetLabel(new Date(moved.start), new Date(moved.end))
    const canRevert = new Date(prevStart).getTime() >= Date.now() - 60_000
    showUndo(
      `已调整至 ${label}`,
      canRevert
        ? async () => {
            const reverted = await movePlan(
              moved.id,
              moved.version,
              prevStart,
              prevEnd,
              'UNDO_REVERT',
            )
            await load()
            void loadUpcomingPlans()
            flashHighlight(reverted.id)
            ElMessage.success('已撤销调整')
          }
        : null,
    )
    void load()
    void loadUpcomingPlans()
    if (viewMode.value === 'day') void loadMiniCalendarMarks(miniCalendarMonth.value)
  } catch (error) {
    notifyError(error)
    await load()
  } finally {
    actionBusy.value = false
  }
}

function handleGridMove(
  plan: PlanItem,
  start: Date,
  end: Date,
  feedbackSource: MoveFeedbackSource,
) {
  void commitMove(plan, toOffsetIso(start), toOffsetIso(end), feedbackSource)
}

async function handleDoneTarget(target: PopoverTaskActionTarget) {
  actionBusy.value = true
  try {
    await doneTask(target.taskId, target.taskVersion ?? undefined)
    plans.value = plans.value.filter((p) => p.taskId !== target.taskId)
    upcomingPlans.value = upcomingPlans.value.filter((p) => p.taskId !== target.taskId)
    calendarItems.value = calendarItems.value.filter((c) => c.taskId !== target.taskId)
    delete detailCache.value[target.taskId]
    closePopover()
    showUndo(`已完成「${target.title}」`, async () => {
      await restoreTaskWithUndo(target.taskId)
    })
    void load()
    void loadReminders()
    if (viewMode.value === 'day') void loadMiniCalendarMarks(miniCalendarMonth.value)
  } catch (error) {
    notifyError(error)
  } finally {
    actionBusy.value = false
  }
}

function handleDonePlan(plan: PlanItem) {
  void handleDoneTarget({
    taskId: plan.taskId,
    planId: plan.id,
    taskVersion: plan.taskVersion ?? null,
    title: plan.title?.trim() || '日程',
  })
}

function handleDoneDeadline(marker: DeadlineMarker) {
  void handleDoneTarget({
    taskId: marker.taskId,
    planId: marker.planId ?? null,
    taskVersion: marker.taskVersion ?? null,
    title: marker.title,
  })
}

async function handleReplanSingle(plan: PlanItem) {
  actionBusy.value = true
  try {
    const updated = await replanSingle(plan.id)
    const idx = plans.value.findIndex((p) => p.id === plan.id)
    if (idx >= 0) {
      const next = [...plans.value]
      next[idx] = updated
      plans.value = next
    }
    closePopover()
    const newStart = new Date(updated.start)
    if (
      !Number.isNaN(newStart.getTime()) &&
      (newStart < scheduleRange.value.from || newStart >= scheduleRange.value.to)
    ) {
      anchor.value = startOfDay(newStart)
    }
    await load()
    void loadUpcomingPlans()
    if (viewMode.value === 'day') void loadMiniCalendarMarks(miniCalendarMonth.value)
    if (!Number.isNaN(newStart.getTime())) {
      void nextTick(() => {
        void timeGridRef.value?.scrollToMinutes(minutesOfDay(newStart), 'smooth')
      })
    }
    flashHighlight(updated.id)
    ElMessage.success(`已重新排程至 ${formatDragTargetLabel(newStart, new Date(updated.end), true)}`)
  } catch (error) {
    notifyError(error)
  } finally {
    actionBusy.value = false
  }
}

async function handleReopenTarget(target: PopoverTaskActionTarget) {
  actionBusy.value = true
  try {
    await reopenTask(target.taskId, target.taskVersion ?? undefined)
    plans.value = plans.value.filter((p) => p.taskId !== target.taskId)
    upcomingPlans.value = upcomingPlans.value.filter((p) => p.taskId !== target.taskId)
    calendarItems.value = calendarItems.value.filter((c) => c.taskId !== target.taskId)
    delete detailCache.value[target.taskId]
    closePopover()
    showUndo('已退回待办收件箱', async () => {
      await restoreTaskWithUndo(target.taskId)
    })
    void load()
    if (viewMode.value === 'day') void loadMiniCalendarMarks(miniCalendarMonth.value)
  } catch (error) {
    notifyError(error)
  } finally {
    actionBusy.value = false
  }
}

async function handleRemoveTarget(target: PopoverTaskActionTarget) {
  actionBusy.value = true
  try {
    await cancelTask(target.taskId, target.taskVersion ?? undefined)
    plans.value = plans.value.filter((p) => p.taskId !== target.taskId)
    upcomingPlans.value = upcomingPlans.value.filter((p) => p.taskId !== target.taskId)
    calendarItems.value = calendarItems.value.filter((c) => c.taskId !== target.taskId)
    delete detailCache.value[target.taskId]
    closePopover()
    showUndo('已移出日程（7 天内可在收件箱历史找回）', async () => {
      await restoreTaskWithUndo(target.taskId)
    })
    void load()
    void loadReminders()
    if (viewMode.value === 'day') void loadMiniCalendarMarks(miniCalendarMonth.value)
  } catch (error) {
    notifyError(error)
  } finally {
    actionBusy.value = false
  }
}

async function restoreTaskWithUndo(taskId: string) {
  await undoTask(taskId)
  delete detailCache.value[taskId]
  await load()
  const stillHasPlan = plans.value.some((p) => p.taskId === taskId)
  if (!stillHasPlan) {
    await replan(toOffsetIso(scheduleRange.value.from), toOffsetIso(scheduleRange.value.to))
    await load()
  }
  void loadUpcomingPlans()
  ElMessage.success('已撤销操作')
}

// =========================================================================
// P4：多格式导出（PNG 卡片图 / 懒加载 jspdf A4 PDF / 系统日历 .ics）
// =========================================================================

function buildExportPayload() {
  return {
    viewMode: viewMode.value,
    period: periodHeader.value,
    days: scheduleRange.value.days,
    anchorMonth: anchor.value.getMonth(),
    plans: plans.value,
    multiDayByDay: multiDayByDay.value,
    deadlinesByDay: deadlinesByDay.value,
  }
}

async function handleExportPng() {
  exporting.value = true
  try {
    await exportSchedulePng(buildExportPayload())
    ElMessage.success('已导出高清日程图片（PNG）')
  } catch (error) {
    notifyError(error)
  } finally {
    exporting.value = false
  }
}

async function handleExportPdf() {
  exporting.value = true
  try {
    await exportSchedulePdf(buildExportPayload())
    ElMessage.success('已导出 A4 日程文档（PDF）')
  } catch (error) {
    notifyError(error)
  } finally {
    exporting.value = false
  }
}

async function handleExportIcs() {
  exporting.value = true
  try {
    const from = scheduleRange.value.from
    const to =
      viewMode.value === 'day'
        ? addDays(scheduleRange.value.from, 30)
        : scheduleRange.value.to
    const blob = await exportPlansIcs(toOffsetIso(from), toOffsetIso(to))
    const url = URL.createObjectURL(blob)
    const link = document.createElement('a')
    link.href = url
    link.download = 'glean-plans.ics'
    document.body.appendChild(link)
    link.click()
    document.body.removeChild(link)
    URL.revokeObjectURL(url)
    ElMessage.success('已导出系统日历文件（.ics）')
  } catch (error) {
    notifyError(error)
  } finally {
    exporting.value = false
  }
}

// =========================================================================
// P3：提醒轮询、临近提示条与交互闭环
// =========================================================================

let reminderSeq = 0
const REMINDER_REFRESH_MS = 30_000
let reminderTimer: ReturnType<typeof setInterval> | null = null

async function loadReminders() {
  const seq = ++reminderSeq
  reminderLoading.value = true
  try {
    const items = await fetchPendingReminders()
    if (seq !== reminderSeq) return
    reminders.value = items
  } catch {
    // 提醒拉取失败不阻塞日程主视图
  } finally {
    if (seq === reminderSeq) reminderLoading.value = false
  }
}

async function loadUpcomingPlans() {
  try {
    const now = new Date()
    const from = new Date(now.getTime() - 10 * 60_000)
    const to = new Date(now.getTime() + 45 * 60_000)
    upcomingPlans.value = await fetchPlans(toOffsetIso(from), toOffsetIso(to))
  } catch {
    // 静默降级，不影响主日历
  }
}

function dismissNextUp(planId: string) {
  const next = new Set(dismissedNextUpIds.value)
  next.add(planId)
  dismissedNextUpIds.value = next
}

function handleLocateNextUp(plan: PlanItem) {
  void focusPlanOnCalendar(plan.start, plan.id, plan.taskId)
}

function handleLocateReminder(item: ReminderItem) {
  const targetIso = item.planStart || item.triggerAt
  void focusPlanOnCalendar(targetIso, item.planId, item.taskId)
}

async function handleReminderSnooze(item: ReminderItem, minutes: 10 | 30) {
  reminderBusyId.value = item.id
  try {
    const until = new Date(Date.now() + minutes * 60_000).toISOString()
    await snoozeReminder(item.id, until)
    ElMessage.success(`${minutes} 分钟后再提醒`)
    await loadReminders()
  } catch (error) {
    notifyError(error)
  } finally {
    reminderBusyId.value = null
  }
}

async function handleReminderComplete(item: ReminderItem) {
  reminderBusyId.value = item.id
  try {
    await doneTask(item.taskId)
    await ackReminder(item.id, 'ACKED').catch(() => {})
    plans.value = plans.value.filter((p) => p.taskId !== item.taskId)
    upcomingPlans.value = upcomingPlans.value.filter((p) => p.taskId !== item.taskId)
    delete detailCache.value[item.taskId]
    ElMessage.success(`已完成「${item.taskTitle?.trim() || '日程'}」`)
    await Promise.all([loadReminders(), load()])
  } catch (error) {
    notifyError(error)
  } finally {
    reminderBusyId.value = null
  }
}

async function handleReminderAck(item: ReminderItem) {
  reminderBusyId.value = item.id
  try {
    await ackReminder(item.id, 'ACKED')
    reminders.value = reminders.value.filter((r) => r.id !== item.id)
    ElMessage.success('已确认提醒')
    void loadReminders()
  } catch (error) {
    notifyError(error)
  } finally {
    reminderBusyId.value = null
  }
}

async function handleReminderAckAll() {
  if (reminders.value.length === 0 || ackAllBusy.value) return
  ackAllBusy.value = true
  try {
    const res = await ackAllReminders()
    reminders.value = []
    ElMessage.success(res.ackedCount > 0 ? `已将 ${res.ackedCount} 条提醒标为已读` : '暂无待确认提醒')
  } catch (error) {
    notifyError(error)
  } finally {
    ackAllBusy.value = false
  }
}

function tickPoll() {
  nowMs.value = Date.now()
  void loadReminders()
  void loadUpcomingPlans()
}

function stopReminderTimer() {
  if (reminderTimer) {
    clearInterval(reminderTimer)
    reminderTimer = null
  }
}

function startReminderTimer() {
  stopReminderTimer()
  reminderTimer = setInterval(tickPoll, REMINDER_REFRESH_MS)
}

function onVisibilityChange() {
  if (document.visibilityState === 'visible') {
    tickPoll()
    startReminderTimer()
  } else {
    stopReminderTimer()
  }
}

onMounted(() => {
  void load()
  tickPoll()
  startReminderTimer()
  document.addEventListener('visibilitychange', onVisibilityChange)
})

onBeforeUnmount(() => {
  stopReminderTimer()
  clearUndo()
  if (highlightTimer) clearTimeout(highlightTimer)
  if (highlightDeadlineTimer) clearTimeout(highlightDeadlineTimer)
  document.removeEventListener('visibilitychange', onVisibilityChange)
})
</script>

<template>
  <section class="sched-page">
    <ScheduleToolbar
      :view-mode="viewMode"
      :period="periodHeader"
      :summary-text="periodSummaryText"
      :loading="loading"
      :exporting="exporting"
      :pending-reminder-count="reminders.length"
      :reminder-open="reminderOpen"
      :can-export-ics="canExportIcs"
      @update:view-mode="switchViewMode"
      @prev="shiftRange(-1)"
      @today="shiftRange(0)"
      @next="shiftRange(1)"
      @refresh="load"
      @export-png="handleExportPng"
      @export-pdf="handleExportPdf"
      @export-ics="handleExportIcs"
      @toggle-reminders="reminderOpen = !reminderOpen"
    />

    <!-- 30 分钟内即将开始的日程临近提示条（可关闭） -->
    <NextUpBanner
      :plan="nextUpPlan"
      :now-ms="nowMs"
      @locate="handleLocateNextUp"
      @dismiss="dismissNextUp"
    />

    <!-- 无日程时的轻量引导条（日视图右侧清单已有专属空态，周/月视图展示此条） -->
    <div v-if="!loading && plans.length === 0 && viewMode !== 'day'" class="sched-empty-bar">
      <span>当前时间范围暂无已排日程。可先去</span>
      <RouterLink to="/inbox" class="sched-empty-bar__link">待办信箱</RouterLink>
      <span>确认事项，或</span>
      <RouterLink to="/arrange" class="sched-empty-bar__link">前往日程安排 →</RouterLink>
    </div>

    <!-- 主工作区：周/月视图右侧挂可折叠提醒面板；日视图升级为「左侧舒展时间轴 + 右侧双卡聚焦侧栏」 -->
    <div class="sched-workspace" :class="{ 'is-day-workbench': viewMode === 'day' }">
      <div v-loading="loading" class="sched-surface">
        <ScheduleTimeGrid
          v-if="viewMode === 'week' || viewMode === 'day'"
          ref="timeGridRef"
          :view-mode="viewMode"
          :days="scheduleRange.days"
          :plans="plans"
          :multi-day-by-day="multiDayByDay"
          :deadlines-by-day="deadlinesByDay"
          :selected-plan-id="selectedPlan?.id"
          :highlighted-plan-id="highlightedPlanId"
          :selected-deadline-id="selectedDeadline?.id"
          :highlighted-deadline-id="highlightedDeadlineId"
          :busy="actionBusy"
          @select-plan="openPlanPopover"
          @select-multi-day="handleSelectAllDay"
          @select-deadline="openDeadlinePopover"
          @jump-deadline="jumpToDeadline"
          @select-day-header="jumpToDayView"
          @move-plan="handleGridMove"
        />

        <ScheduleMonthGrid
          v-else
          :days="scheduleRange.days"
          :anchor-month="anchor.getMonth()"
          :plans="plans"
          :multi-day-by-day="multiDayByDay"
          :deadlines-by-day="deadlinesByDay"
          :selected-plan-id="selectedPlan?.id"
          :selected-deadline-id="selectedDeadline?.id"
          @select-day="jumpToDayView"
          @select-plan="openPlanPopover"
          @select-deadline="openDeadlinePopover"
          @select-multi-day="handleSelectAllDay"
        />
      </div>

      <ScheduleDaySidebar
        v-if="viewMode === 'day'"
        :anchor="anchor"
        :plans="plans"
        :deadlines="activeDayDeadlines"
        :multi-day-entries="activeDayMultiEntries"
        :marked-day-keys="effectiveMiniMarks"
        :highlighted-plan-id="highlightedPlanId"
        :highlighted-deadline-id="highlightedDeadlineId"
        :busy="actionBusy"
        @select-date="jumpToDayView"
        @browse-month="loadMiniCalendarMarks"
        @focus-plan="handleDaySidebarFocus"
        @complete-plan="handleDonePlan"
        @focus-deadline="jumpToDeadline"
        @open-deadline-detail="handleOpenDeadlineFromEvent"
        @complete-deadline="handleDoneDeadline"
        @select-multi-day="handleSelectAllDay"
      />

      <ScheduleReminderPanel
        :visible="reminderOpen"
        :reminders="reminders"
        :loading="reminderLoading"
        :busy-id="reminderBusyId"
        :ack-all-busy="ackAllBusy"
        :now-ms="nowMs"
        :force-drawer="viewMode === 'day'"
        @close="reminderOpen = false"
        @refresh="loadReminders"
        @locate="handleLocateReminder"
        @snooze="handleReminderSnooze"
        @complete="handleReminderComplete"
        @ack="handleReminderAck"
        @ack-all="handleReminderAckAll"
      />
    </div>

    <!-- 卡片 / DDL 旗标点击详情浮层 -->
    <ScheduleEventPopover
      :plan="selectedPlan"
      :deadline-item="selectedDeadline"
      :anchor-rect="popoverRect"
      :task-detail="activeTaskDetail"
      :detail-loading="detailLoading"
      :action-busy="actionBusy"
      @close="closePopover"
      @move="commitMove"
      @done="handleDoneTarget"
      @replan-single="handleReplanSingle"
      @go-arrange="goToArrange"
      @reopen="handleReopenTarget"
      @remove="handleRemoveTarget"
    />

    <!-- 5 秒撤销提示条 -->
    <ScheduleUndoToast :state="undoState" @undo="runUndo" @dismiss="clearUndo" />
  </section>
</template>

<style scoped>
.sched-page {
  display: flex;
  flex-direction: column;
}

.sched-empty-bar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px;
  margin-bottom: 12px;
  padding: 9px 14px;
  border-radius: 12px;
  background: var(--paper, #ffffff);
  border: 1px solid var(--line, #e6ecea);
  font-size: 12.5px;
  color: var(--muted, #64748b);
}

.sched-empty-bar__link {
  color: var(--pine, #1b6b5a);
  font-weight: 600;
  text-decoration: underline;
  text-underline-offset: 2px;
}

.sched-workspace {
  display: flex;
  align-items: flex-start;
  gap: 16px;
  min-width: 0;
}

.sched-surface {
  flex: 1;
  min-width: 0;
  background: var(--paper, #ffffff);
  border: 1px solid var(--line, #e6ecea);
  border-radius: var(--radius-card, 16px);
  box-shadow: var(--shadow-card, 0 2px 12px rgba(15, 35, 30, 0.04));
  overflow: hidden;
}

@media (max-width: 1024px) {
  .sched-workspace.is-day-workbench {
    flex-direction: column;
  }

  .sched-workspace.is-day-workbench .sched-surface {
    width: 100%;
  }
}
</style>
