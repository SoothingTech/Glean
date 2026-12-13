<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import type { MoveFeedbackSource, PlanItem } from '@/types/api'
import { useScheduleDrag } from '@/composables/useScheduleDrag'
import {
  ACTIVE_END_HOUR,
  ACTIVE_START_HOUR,
  clampNumber,
  dateAtMinutes,
  dayKey,
  DAY_MINUTES,
  formatHm,
  isToday,
  minutesOfDay,
  weekdayShort,
} from '@/utils/scheduleDates'
import {
  buildElasticTimeScale,
  buildWeekElasticScale,
  computeAxisTicks,
  type AxisKeyPointInput,
  type ElasticDdlInput,
  type ElasticIntervalInput,
  type ElasticTimeScale,
} from '@/utils/scheduleElasticScale'
import type { AllDayEntry, DeadlineMarker } from '@/utils/scheduleMeta'
import ScheduleAllDayStrip from './ScheduleAllDayStrip.vue'
import ScheduleEventCard from './ScheduleEventCard.vue'
import type { PopoverRect } from './ScheduleEventPopover.vue'

const props = defineProps<{
  viewMode: 'week' | 'day'
  days: Date[]
  plans: PlanItem[]
  multiDayByDay: Record<string, AllDayEntry[]>
  deadlinesByDay: Record<string, DeadlineMarker[]>
  selectedPlanId?: string | null
  highlightedPlanId?: string | null
  selectedDeadlineId?: string | null
  highlightedDeadlineId?: string | null
  busy?: boolean
}>()

const emit = defineEmits<{
  selectPlan: [plan: PlanItem, rect: PopoverRect]
  selectMultiDay: [entry: AllDayEntry, event: MouseEvent]
  selectDeadline: [marker: DeadlineMarker, rect: PopoverRect]
  jumpDeadline: [marker: DeadlineMarker]
  selectDayHeader: [day: Date]
  movePlan: [plan: PlanItem, start: Date, end: Date, feedbackSource: MoveFeedbackSource]
}>()

const isDay = computed(() => props.viewMode === 'day')
const scrollRef = ref<HTMLElement | null>(null)
const colsRef = ref<HTMLElement | null>(null)

// 当前时间线每 60s 刷新一次
const now = ref(new Date())
let clockTimer: ReturnType<typeof setInterval> | null = null

const nowMinutes = computed(() => minutesOfDay(now.value))
const nowTimeLabel = computed(() => formatHm(now.value))
const todayIndex = computed(() => props.days.findIndex((d) => isToday(d)))

// =========================================================================
// 非活跃时段折叠（默认仅展开 08:00–22:00；有日程或拖拽靠近边界时智能展开）
// =========================================================================

const userEarlyOverride = ref<boolean | null>(null)
const userLateOverride = ref<boolean | null>(null)
const dragEarlyExpanded = ref(false)
const dragLateExpanded = ref(false)

/**
 * 统计落在 00:00–08:00 与 22:00–24:00 内的排程与 DDL 数量：
 * - 仅有排程日程落在非活跃时段时才自动展开；
 * - 纯 DDL（尤其 23:59 截止）不强撑折叠区，而是在折叠提示条清晰汇总数量。
 */
const offHoursCounts = computed(() => {
  let earlyPlans = 0
  let latePlans = 0
  let earlyDdls = 0
  let lateDdls = 0
  let late2359Ddls = 0
  if (props.days.length === 0) {
    return { earlyPlans, latePlans, earlyDdls, lateDdls, late2359Ddls }
  }
  const rangeStart = dateAtMinutes(props.days[0], 0)
  const rangeEnd = dateAtMinutes(props.days[props.days.length - 1], DAY_MINUTES)

  for (const plan of props.plans) {
    const s = new Date(plan.start)
    const e = new Date(plan.end)
    if (Number.isNaN(s.getTime()) || Number.isNaN(e.getTime())) continue
    if (s >= rangeEnd || e <= rangeStart) continue

    const sMin = s < rangeStart ? 0 : minutesOfDay(s)
    const eMin = e > rangeEnd ? DAY_MINUTES : minutesOfDay(e)
    if (sMin < ACTIVE_START_HOUR * 60) earlyPlans++
    if (eMin > ACTIVE_END_HOUR * 60) latePlans++
  }

  for (const day of props.days) {
    const markers = props.deadlinesByDay[dayKey(day)] ?? []
    for (const m of markers) {
      if (m.minutes < ACTIVE_START_HOUR * 60) {
        earlyDdls++
      } else if (m.minutes > ACTIVE_END_HOUR * 60) {
        lateDdls++
        if (m.timeLabel === '23:59') late2359Ddls++
      }
    }
  }
  return { earlyPlans, latePlans, earlyDdls, lateDdls, late2359Ddls }
})

const earlyExpanded = computed(
  () =>
    dragEarlyExpanded.value ||
    (userEarlyOverride.value !== null
      ? userEarlyOverride.value
      : offHoursCounts.value.earlyPlans > 0),
)

const lateExpanded = computed(
  () =>
    dragLateExpanded.value ||
    (userLateOverride.value !== null
      ? userLateOverride.value
      : offHoursCounts.value.latePlans > 0),
)

const earlyFoldLabel = computed(() => {
  if (earlyExpanded.value) return '收起清晨 00:00–08:00'
  const { earlyPlans, earlyDdls } = offHoursCounts.value
  const parts: string[] = []
  if (earlyPlans > 0) parts.push(`${earlyPlans} 项日程`)
  if (earlyDdls > 0) parts.push(`${earlyDdls} 项截止`)
  return parts.length > 0
    ? `清晨 00:00–08:00（含 ${parts.join(' · ')}，点击展开）`
    : '清晨 00:00–08:00（点击展开）'
})

const lateFoldLabel = computed(() => {
  if (lateExpanded.value) return '收起夜间 22:00–24:00'
  const { latePlans, lateDdls, late2359Ddls } = offHoursCounts.value
  const parts: string[] = []
  if (latePlans > 0) parts.push(`${latePlans} 项日程`)
  if (lateDdls > 0) {
    if (late2359Ddls === lateDdls) {
      parts.push(`${lateDdls} 项 23:59 截止`)
    } else {
      parts.push(`${lateDdls} 项截止`)
    }
  }
  return parts.length > 0
    ? `夜间 22:00–24:00（含 ${parts.join(' · ')}，点击展开）`
    : '夜间 22:00–24:00（点击展开）'
})

const visibleStartHour = computed(() => (earlyExpanded.value ? 0 : ACTIVE_START_HOUR))
const visibleEndHour = computed(() => (lateExpanded.value ? 24 : ACTIVE_END_HOUR))
const visibleStartMin = computed(() => visibleStartHour.value * 60)
const visibleEndMin = computed(() => visibleEndHour.value * 60)
const visibleHours = computed(() =>
  Array.from(
    { length: visibleEndHour.value - visibleStartHour.value },
    (_, i) => visibleStartHour.value + i,
  ),
)

// =========================================================================
// 分段线性弹性时间轴（日视图分钟级弹性 / 周视图小时级弹性；拖拽期间锁定坐标系）
// =========================================================================

interface RawDayPlan {
  plan: PlanItem
  startMin: number
  endMin: number
}

const rawPlansByDay = computed<RawDayPlan[][]>(() => {
  return props.days.map((day) => {
    const dayStart = dateAtMinutes(day, 0)
    const dayEnd = dateAtMinutes(day, DAY_MINUTES)
    const list: RawDayPlan[] = []
    for (const plan of props.plans) {
      const s = new Date(plan.start)
      const e = new Date(plan.end)
      if (Number.isNaN(s.getTime()) || Number.isNaN(e.getTime())) continue
      if (s >= dayEnd || e <= dayStart) continue
      const startMin = s <= dayStart ? 0 : Math.round(minutesOfDay(s))
      const endMin = e >= dayEnd ? DAY_MINUTES : Math.max(startMin + 1, Math.round(minutesOfDay(e)))
      list.push({ plan, startMin, endMin })
    }
    list.sort((a, b) => a.startMin - b.startMin || b.endMin - a.endMin)
    return list
  })
})

function buildScaleForRange(rangeStartMin: number, rangeEndMin: number): ElasticTimeScale {
  if (isDay.value) {
    const dayPlans = rawPlansByDay.value[0] ?? []
    const events: ElasticIntervalInput[] = dayPlans
      .map((p) => ({ startMin: p.startMin, endMin: p.endMin }))
      .filter((p) => p.endMin > rangeStartMin && p.startMin < rangeEndMin)
    const day = props.days[0]
    const ddls: ElasticDdlInput[] = day
      ? (props.deadlinesByDay[dayKey(day)] ?? [])
          .filter((m) => m.minutes >= rangeStartMin && m.minutes <= rangeEndMin)
          .map((m) => ({ minutes: m.minutes }))
      : []
    return buildElasticTimeScale(events, ddls, rangeStartMin, rangeEndMin, {
      idlePxPerHour: 32,
      busyPxPerHour: 68,
      minEventPx: 64,
      minShortGapPx: 10,
      minDdlClearancePx: 18,
      minDdlPairGapPx: 28,
    })
  }

  const eventsByDay: ElasticIntervalInput[][] = rawPlansByDay.value.map((list) =>
    list
      .map((p) => ({ startMin: p.startMin, endMin: p.endMin }))
      .filter((p) => p.endMin > rangeStartMin && p.startMin < rangeEndMin),
  )
  const ddlsByDay: ElasticDdlInput[][] = props.days.map((day) =>
    (props.deadlinesByDay[dayKey(day)] ?? [])
      .filter((m) => m.minutes >= rangeStartMin && m.minutes <= rangeEndMin)
      .map((m) => ({ minutes: m.minutes })),
  )
  return buildWeekElasticScale(eventsByDay, ddlsByDay, rangeStartMin, rangeEndMin, {
    emptyHourPx: 38,
    normalHourPx: 52,
    maxDenseHourPx: 112,
    minCardPx: 24,
  })
}

const liveScale = computed<ElasticTimeScale>(() =>
  buildScaleForRange(visibleStartMin.value, visibleEndMin.value),
)
/** 拖拽或拉伸进行中锁定弹性坐标系，松手后再按新数据重算，防止画面跳动 */
const lockedScale = ref<ElasticTimeScale | null>(null)
const effectiveScale = computed<ElasticTimeScale>(() => lockedScale.value ?? liveScale.value)
const canvasHeight = computed(() => Math.max(120, Math.round(effectiveScale.value.totalHeight)))

const isNowInVisibleRange = computed(
  () =>
    todayIndex.value >= 0 &&
    nowMinutes.value >= effectiveScale.value.startMin &&
    nowMinutes.value <= effectiveScale.value.endMin,
)
const isNowInHiddenEarly = computed(
  () => todayIndex.value >= 0 && !earlyExpanded.value && nowMinutes.value < ACTIVE_START_HOUR * 60,
)
const isNowInHiddenLate = computed(
  () => todayIndex.value >= 0 && !lateExpanded.value && nowMinutes.value > ACTIVE_END_HOUR * 60,
)
const nowTopPx = computed(() => effectiveScale.value.minuteToY(nowMinutes.value))

/** 左侧时间轴刻度（常规整点 + 日视图重点起止/DDL 节点，自动消重防碰撞） */
const axisTicks = computed(() => {
  const scale = effectiveScale.value
  const keyPoints: AxisKeyPointInput[] = []
  if (isDay.value && props.days.length > 0) {
    const dayPlans = rawPlansByDay.value[0] ?? []
    for (const p of dayPlans) {
      if (p.endMin <= scale.startMin || p.startMin >= scale.endMin) continue
      if (p.startMin >= scale.startMin && p.startMin <= scale.endMin) {
        keyPoints.push({ minutes: p.startMin, kind: 'event-start' })
      }
      if (p.endMin >= scale.startMin && p.endMin <= scale.endMin) {
        keyPoints.push({ minutes: p.endMin, kind: 'event-end' })
      }
    }
    const dayDdls = props.deadlinesByDay[dayKey(props.days[0])] ?? []
    for (const m of dayDdls) {
      if (m.minutes >= scale.startMin && m.minutes <= scale.endMin) {
        keyPoints.push({ minutes: m.minutes, kind: 'ddl' })
      }
    }
  }
  return computeAxisTicks(
    scale,
    visibleHours.value,
    keyPoints,
    isNowInVisibleRange.value ? nowMinutes.value : null,
  )
})

const earlyOffHoursHeight = computed(() =>
  earlyExpanded.value ? effectiveScale.value.minuteToY(ACTIVE_START_HOUR * 60) : 0,
)
const lateOffHoursTop = computed(() => effectiveScale.value.minuteToY(ACTIVE_END_HOUR * 60))
const lateOffHoursHeight = computed(() =>
  lateExpanded.value
    ? Math.max(0, effectiveScale.value.totalHeight - lateOffHoursTop.value)
    : 0,
)

function toggleEarlySection() {
  userEarlyOverride.value = !earlyExpanded.value
  if (!userEarlyOverride.value) dragEarlyExpanded.value = false
}

function toggleLateSection() {
  const next = !lateExpanded.value
  userLateOverride.value = next
  if (!next) {
    dragLateExpanded.value = false
  } else {
    void nextTick(() => {
      if (scrollRef.value) {
        scrollRef.value.scrollTo({ top: scrollRef.value.scrollHeight, behavior: 'smooth' })
      }
    })
  }
}

function expandOffHoursDuringDrag(which: 'early' | 'late') {
  const prevScale = effectiveScale.value
  const scroller = scrollRef.value
  if (which === 'early' && !earlyExpanded.value) {
    dragEarlyExpanded.value = true
    const nextScale = buildScaleForRange(0, prevScale.endMin)
    const addedPx =
      nextScale.minuteToY(ACTIVE_START_HOUR * 60) - prevScale.minuteToY(ACTIVE_START_HOUR * 60)
    lockedScale.value = nextScale
    void nextTick(() => {
      if (scroller) scroller.scrollTop += addedPx
    })
  } else if (which === 'late' && !lateExpanded.value) {
    dragLateExpanded.value = true
    lockedScale.value = buildScaleForRange(prevScale.startMin, DAY_MINUTES)
  }
}

// =========================================================================
// 真实业务时间重叠分列（日视图卡片严格落在真实分钟弹性坐标内，绝不硬顶下移）
// =========================================================================

interface PositionedPlan {
  plan: PlanItem
  topPx: number
  heightPx: number
  lane: number
  laneCount: number
  startMin: number
  endMin: number
  zIndex: number
  hasVisualStackGap: boolean
}

const layoutByDay = computed<PositionedPlan[][]>(() => {
  const scale = effectiveScale.value
  const vStart = scale.startMin
  const vEnd = scale.endMin
  const maxY = scale.totalHeight

  return props.days.map((day, dayIdx) => {
    const raw = (rawPlansByDay.value[dayIdx] ?? []).filter(
      (item) => item.endMin > vStart && item.startMin < vEnd,
    )
    const dayDdlMins = new Set(
      (props.deadlinesByDay[dayKey(day)] ?? []).map((m) => Math.round(m.minutes)),
    )

    const positioned: PositionedPlan[] = []
    let cluster: RawDayPlan[] = []
    let clusterEnd = -1

    const flushCluster = () => {
      if (cluster.length === 0) return
      const laneEnds: number[] = []
      const assigned: Array<{ item: RawDayPlan; lane: number }> = []

      for (const item of cluster) {
        let lane = laneEnds.findIndex((end) => end <= item.startMin + 0.01)
        if (lane === -1) {
          lane = laneEnds.length
          laneEnds.push(item.endMin)
        } else {
          laneEnds[lane] = item.endMin
        }
        assigned.push({ item, lane })
      }

      const laneCount = Math.max(1, laneEnds.length)
      for (const { item, lane } of assigned) {
        const visStart = Math.max(vStart, item.startMin)
        const visEnd = Math.min(vEnd, item.endMin)
        const topPx = scale.minuteToY(visStart)
        const bottomPx = scale.minuteToY(visEnd)
        const naturalH = Math.max(0, bottomPx - topPx)

        if (isDay.value) {
          // 日视图弹性轴已保证自然高度 >= 64px，仅留 2–3px 底部呼吸缝，绝不把卡片推到后续时刻
          const bottomInset = dayDdlMins.has(Math.round(visEnd)) ? 3 : 2
          const heightPx = Math.max(54, naturalH - bottomInset)
          positioned.push({
            plan: item.plan,
            topPx,
            heightPx: Math.min(heightPx, Math.max(24, maxY - topPx - 1)),
            lane,
            laneCount,
            startMin: item.startMin,
            endMin: item.endMin,
            zIndex: 2,
            hasVisualStackGap: false,
          })
        } else {
          // 周视图已通过小时级弹性扩展避免短卡片溢出到下一时段
          const minWeekH = 24
          const heightPx = Math.min(
            Math.max(minWeekH, naturalH - 1),
            Math.max(minWeekH, maxY - topPx - 1),
          )
          positioned.push({
            plan: item.plan,
            topPx,
            heightPx,
            lane,
            laneCount,
            startMin: item.startMin,
            endMin: item.endMin,
            zIndex: 2,
            hasVisualStackGap: false,
          })
        }
      }
      cluster = []
      clusterEnd = -1
    }

    for (const item of raw) {
      if (cluster.length === 0) {
        cluster.push(item)
        clusterEnd = item.endMin
      } else if (item.startMin < clusterEnd - 0.01) {
        cluster.push(item)
        clusterEnd = Math.max(clusterEnd, item.endMin)
      } else {
        flushCluster()
        cluster.push(item)
        clusterEnd = item.endMin
      }
    }
    flushCluster()

    positioned.sort((a, b) => a.topPx - b.topPx || a.lane - b.lane)
    const lastByLane = new Map<string, PositionedPlan>()
    positioned.forEach((card, idx) => {
      card.zIndex = 2 + Math.min(idx, 7)
      // 仅在周视图极端密集小时触发 112px 上限导致两张超短卡贴边时，做 1px 轻量分层，不推入后续小时
      if (!isDay.value) {
        const laneKey = `${card.laneCount}:${card.lane}`
        const prev = lastByLane.get(laneKey)
        if (prev && prev.endMin <= card.startMin + 0.01) {
          const prevBottom = prev.topPx + prev.heightPx
          if (prevBottom > card.topPx - 1) {
            prev.heightPx = Math.max(21, Math.min(prev.heightPx, card.topPx - prev.topPx - 1))
            card.hasVisualStackGap = true
          }
        }
        lastByLane.set(laneKey, card)
      }
    })

    return positioned
  })
})

function cardWrapperStyle(item: PositionedPlan) {
  const widthPct = 100 / item.laneCount
  const leftPct = item.lane * widthPct
  const gap = item.laneCount > 1 ? 3 : 0
  return {
    top: `${item.topPx}px`,
    height: `${item.heightPx}px`,
    left: `calc(${leftPct}% + 4px)`,
    width: `calc(${widthPct}% - ${8 + gap}px)`,
    zIndex: item.zIndex,
  }
}

// =========================================================================
// 时间轴上的 DDL 虚线 + 旗标胶囊（始终高于卡片悬停层，多条合并改用稳定点击浮层）
// =========================================================================

interface TimelineDeadlineGroup {
  key: string
  minutes: number
  timeLabel: string
  topPx: number
  edgeMode: 'top' | 'middle' | 'bottom'
  markers: DeadlineMarker[]
}

const deadlineGroupsByDay = computed<TimelineDeadlineGroup[][]>(() => {
  const scale = effectiveScale.value
  const vStart = scale.startMin
  const vEnd = scale.endMin
  const maxY = scale.totalHeight

  return props.days.map((day, dayIdx) => {
    const dayPlans = rawPlansByDay.value[dayIdx] ?? []
    const list = (props.deadlinesByDay[dayKey(day)] ?? [])
      .filter((m) => m.minutes >= vStart && m.minutes <= vEnd)
      .sort((a, b) => a.minutes - b.minutes)

    const groups: TimelineDeadlineGroup[] = []
    for (const marker of list) {
      const last = groups[groups.length - 1]
      if (last && Math.abs(marker.minutes - last.minutes) <= 10) {
        last.markers.push(marker)
      } else {
        const rawTop = scale.minuteToY(marker.minutes)
        const topPx = clampNumber(rawTop, 1, Math.max(1, maxY - 1))

        let edgeMode: 'top' | 'middle' | 'bottom' = 'middle'
        if (topPx > maxY - 18) {
          edgeMode = 'bottom'
        } else if (topPx < 14) {
          edgeMode = 'top'
        } else {
          // 若某日程恰好在该 DDL 时刻结束且无日程紧接开始，旗标贴虚线下方对齐，完全不压卡片底边
          const endsAtDdl = dayPlans.some((p) => Math.abs(p.endMin - marker.minutes) <= 1)
          const startsAtDdl = dayPlans.some((p) => Math.abs(p.startMin - marker.minutes) <= 1)
          if (endsAtDdl && !startsAtDdl && topPx < maxY - 26) {
            edgeMode = 'top'
          } else if (startsAtDdl && !endsAtDdl && topPx > 26) {
            edgeMode = 'bottom'
          }
        }

        groups.push({
          key: `${dayKey(day)}-${marker.minutes}-${marker.id}`,
          minutes: marker.minutes,
          timeLabel: marker.timeLabel,
          topPx,
          edgeMode,
          markers: [marker],
        })
      }
    }
    return groups
  })
})

function isGroupSelected(group: TimelineDeadlineGroup): boolean {
  return Boolean(
    props.selectedDeadlineId && group.markers.some((m) => m.id === props.selectedDeadlineId),
  )
}

function isGroupHighlighted(group: TimelineDeadlineGroup): boolean {
  return Boolean(
    props.highlightedDeadlineId &&
      group.markers.some((m) => m.id === props.highlightedDeadlineId),
  )
}

// 合并 DDL 旗标的稳定 click-to-toggle 浮层
const openDdlGroupKey = ref<string | null>(null)
const ddlGroupDropRef = ref<HTMLElement | null>(null)
const ddlGroupTriggerEl = ref<HTMLElement | null>(null)
const ddlGroupPos = ref({ top: 0, left: 0 })

const activeMergedDdlGroup = computed<TimelineDeadlineGroup | null>(() => {
  if (!openDdlGroupKey.value) return null
  for (const list of deadlineGroupsByDay.value) {
    const found = list.find((g) => g.key === openDdlGroupKey.value)
    if (found) return found
  }
  return null
})

function positionMergedDdlDropdown() {
  const trigger = ddlGroupTriggerEl.value
  if (!trigger) return
  const r = trigger.getBoundingClientRect()
  const dropW = ddlGroupDropRef.value?.offsetWidth || 276
  const dropH = ddlGroupDropRef.value?.offsetHeight || 180
  const margin = 12
  const left = clampNumber(r.left, margin, Math.max(margin, window.innerWidth - dropW - margin))
  let top = r.bottom + 6
  if (top + dropH > window.innerHeight - margin) {
    top = Math.max(margin, r.top - dropH - 6)
  }
  ddlGroupPos.value = { top: Math.round(top), left: Math.round(left) }
}

async function toggleMergedDdlGroup(group: TimelineDeadlineGroup, event: MouseEvent) {
  if (event.button !== 0) return
  event.stopPropagation()
  if (openDdlGroupKey.value === group.key) {
    openDdlGroupKey.value = null
    ddlGroupTriggerEl.value = null
    return
  }
  openDdlGroupKey.value = group.key
  ddlGroupTriggerEl.value = event.currentTarget as HTMLElement | null
  await nextTick()
  positionMergedDdlDropdown()
}

function closeMergedDdlDropdown() {
  openDdlGroupKey.value = null
  ddlGroupTriggerEl.value = null
}

function onGlobalPointerDownForDdlGroup(event: PointerEvent) {
  if (!openDdlGroupKey.value) return
  const target = event.target as HTMLElement | null
  if (!target) return
  if (ddlGroupDropRef.value?.contains(target)) return
  if (target.closest('.tgrid__ddl-flag--group')) return
  closeMergedDdlDropdown()
}

function onGlobalKeyDownForDdlGroup(event: KeyboardEvent) {
  if (event.key === 'Escape' && openDdlGroupKey.value) {
    closeMergedDdlDropdown()
  }
}

function handleSingleDeadlineClick(marker: DeadlineMarker, event: MouseEvent) {
  if (event.button !== 0) return
  event.stopPropagation()
  closeMergedDdlDropdown()
  const el = event.currentTarget as HTMLElement | null
  if (!el) return
  const r = el.getBoundingClientRect()
  emit('selectDeadline', marker, {
    top: r.top,
    left: r.left,
    right: r.right,
    bottom: r.bottom,
    width: r.width,
    height: r.height,
  })
}

function handleMergedDeadlinePick(marker: DeadlineMarker, event: MouseEvent) {
  const anchor = ddlGroupTriggerEl.value ?? (event.currentTarget as HTMLElement | null)
  const r = anchor?.getBoundingClientRect() ?? new DOMRect(window.innerWidth / 2, 140, 200, 28)
  closeMergedDdlDropdown()
  emit('selectDeadline', marker, {
    top: r.top,
    left: r.left,
    right: r.right,
    bottom: r.bottom,
    width: r.width,
    height: r.height,
  })
}

// =========================================================================
// 拖拽改期 + 对称上下边缘拉伸（解耦至 useScheduleDrag Composable）
// =========================================================================

const { drag, dragPreview, startDragSession, shouldSuppressCardClick } = useScheduleDrag({
  isDay,
  days: computed(() => props.days),
  plans: computed(() => props.plans),
  busy: computed(() => Boolean(props.busy)),
  scrollRef,
  colsRef,
  liveScale,
  effectiveScale,
  lockedScale,
  earlyExpanded,
  lateExpanded,
  expandOffHours: expandOffHoursDuringDrag,
  onBeforeStart: closeMergedDdlDropdown,
  onCommitMove: (plan, start, end, mode) =>
    emit('movePlan', plan, start, end, mode === 'move' ? 'DRAG_MOVE' : 'RESIZE_DURATION'),
})

function openCardDetail(item: PositionedPlan, event: MouseEvent | KeyboardEvent) {
  if (drag.value?.activated || shouldSuppressCardClick()) return
  closeMergedDdlDropdown()
  const target = (event.currentTarget as HTMLElement | null)?.closest('.sched-card') as HTMLElement | null
  const el = target ?? (event.currentTarget as HTMLElement | null)
  if (!el) return
  const r = el.getBoundingClientRect()
  const rect: PopoverRect = {
    top: r.top,
    left: r.left,
    right: r.right,
    bottom: r.bottom,
    width: r.width,
    height: r.height,
  }
  emit('selectPlan', item.plan, rect)
}

// =========================================================================
// 滚动定位（自动展开清晨/夜间并按弹性时间轴精确滚动至视口居中）
// =========================================================================

async function scrollToMinutes(
  minutes: number,
  behavior: ScrollBehavior = 'auto',
  align: 'center' | 'top' = 'center',
) {
  let expanded = false
  if (minutes < ACTIVE_START_HOUR * 60 && !earlyExpanded.value) {
    userEarlyOverride.value = true
    expanded = true
  } else if (minutes > ACTIVE_END_HOUR * 60 && !lateExpanded.value) {
    userLateOverride.value = true
    expanded = true
  }
  if (expanded) {
    await nextTick()
    await nextTick()
  }
  const el = scrollRef.value
  if (!el) return
  const scale = effectiveScale.value
  const yInCanvas = scale.minuteToY(minutes)
  const topFoldBar = el.querySelector('.tgrid__fold-bar--top') as HTMLElement | null
  const topOffset = topFoldBar ? topFoldBar.offsetHeight : 0
  const maxScroll = Math.max(0, el.scrollHeight - el.clientHeight)

  const desiredTop =
    align === 'top'
      ? topOffset + yInCanvas - 28
      : topOffset + yInCanvas - el.clientHeight / 2
  const target = clampNumber(desiredTop, 0, maxScroll)
  el.scrollTo({ top: target, behavior })
}

function scrollToDefaultActiveSlot(behavior: ScrollBehavior = 'auto') {
  const el = scrollRef.value
  if (!el) return
  if (!earlyExpanded.value) {
    if (isDay.value && todayIndex.value >= 0) {
      const m = minutesOfDay(new Date())
      if (m > ACTIVE_START_HOUR * 60 + 90 && m < ACTIVE_END_HOUR * 60) {
        void scrollToMinutes(m, behavior, 'center')
        return
      }
    }
    el.scrollTo({ top: 0, behavior })
    return
  }
  void scrollToMinutes(ACTIVE_START_HOUR * 60, behavior, 'top')
}

defineExpose({
  scrollToMinutes,
  scrollToDefaultActiveSlot,
})

watch(
  () => [props.viewMode, props.days.map((d) => dayKey(d)).join(',')],
  async () => {
    closeMergedDdlDropdown()
    userEarlyOverride.value = null
    userLateOverride.value = null
    dragEarlyExpanded.value = false
    dragLateExpanded.value = false
    await nextTick()
    scrollToDefaultActiveSlot('auto')
  },
)

onMounted(async () => {
  clockTimer = setInterval(() => {
    now.value = new Date()
  }, 60_000)
  document.addEventListener('pointerdown', onGlobalPointerDownForDdlGroup, true)
  window.addEventListener('keydown', onGlobalKeyDownForDdlGroup)
  window.addEventListener('resize', positionMergedDdlDropdown)
  await nextTick()
  scrollToDefaultActiveSlot('auto')
})

onBeforeUnmount(() => {
  if (clockTimer) clearInterval(clockTimer)
  document.removeEventListener('pointerdown', onGlobalPointerDownForDdlGroup, true)
  window.removeEventListener('keydown', onGlobalKeyDownForDdlGroup)
  window.removeEventListener('resize', positionMergedDdlDropdown)
})
</script>

<template>
  <div
    class="tgrid"
    :class="{ 'is-dragging': Boolean(drag?.activated), 'is-day': isDay }"
    @contextmenu.prevent
  >
    <!-- 顶部日期列头 -->
    <div class="tgrid__head">
      <div class="tgrid__corner mono">GMT+8</div>
      <div
        class="tgrid__head-cols"
        :style="{ gridTemplateColumns: `repeat(${days.length}, minmax(0, 1fr))` }"
      >
        <button
          v-for="day in days"
          :key="dayKey(day)"
          type="button"
          class="tgrid__day-head"
          :class="{
            'is-today': isToday(day),
            'is-weekend': day.getDay() === 0 || day.getDay() === 6,
            'is-clickable': days.length > 1,
          }"
          :title="days.length > 1 ? `点击切换到 ${day.getMonth() + 1}月${day.getDate()}日 日视图` : undefined"
          @click="days.length > 1 && emit('selectDayHeader', day)"
        >
          <span class="tgrid__wday">{{ weekdayShort(day) }}</span>
          <span class="tgrid__date-num mono">{{ day.getDate() }}</span>
        </button>
      </div>
    </div>

    <!-- 全天 / 截止精简栏（跨天事项 + 稳定点击展开的 ⚑ N 项截止计数胶囊） -->
    <ScheduleAllDayStrip
      :days="days"
      :multi-day-by-day="multiDayByDay"
      :deadlines-by-day="deadlinesByDay"
      @select-multi-day="(entry, ev) => emit('selectMultiDay', entry, ev)"
      @jump-deadline="(marker) => emit('jumpDeadline', marker)"
    />

    <!-- 可滚动时间轴区域（默认折叠 00:00–08:00 与 22:00–24:00） -->
    <div ref="scrollRef" class="tgrid__scroll" :class="{ 'is-week': !isDay }">
      <!-- 顶部清晨折叠/展开条 -->
      <button
        type="button"
        class="tgrid__fold-bar tgrid__fold-bar--top"
        :class="{ 'has-ddl': !earlyExpanded && offHoursCounts.earlyDdls > 0 }"
        @click="toggleEarlySection"
      >
        <span class="tgrid__fold-chev" :class="{ 'is-open': earlyExpanded }" aria-hidden="true">▾</span>
        <span v-if="!earlyExpanded && offHoursCounts.earlyDdls > 0" class="tgrid__fold-flag" aria-hidden="true">⚑</span>
        <span>{{ earlyFoldLabel }}</span>
        <span v-if="isNowInHiddenEarly" class="tgrid__fold-now mono">当前 {{ nowTimeLabel }}</span>
      </button>

      <!-- 核心时间网格（弹性时间轴） -->
      <div class="tgrid__canvas" :style="{ height: `${canvasHeight}px` }">
        <!-- 左侧整点刻度 + 日视图重点起止/DDL 节点 + 当前时间胶囊 -->
        <div class="tgrid__gutter" aria-hidden="true">
          <div
            v-for="tick in axisTicks.hourTicks"
            :key="tick.hour"
            class="tgrid__hour-label mono"
            :class="{
              'is-active-hour': tick.hour >= ACTIVE_START_HOUR && tick.hour <= ACTIVE_END_HOUR,
              'is-hidden': tick.hidden,
            }"
            :style="{ top: `${tick.y}px` }"
          >
            {{ tick.label }}
          </div>

          <!-- 日视图重点时间节点微标（日程起止时刻 & DDL 时刻） -->
          <div
            v-for="kt in axisTicks.keyTicks"
            :key="kt.key"
            class="tgrid__key-tick mono"
            :class="[`is-${kt.kind}`, `is-edge-${kt.edge}`]"
            :style="{ top: `${kt.labelY}px` }"
          >
            <span class="tgrid__key-dot" />
            <span>{{ kt.label }}</span>
          </div>

          <div
            v-if="isNowInVisibleRange"
            class="tgrid__now-pill mono"
            :style="{ top: `${nowTopPx}px` }"
          >
            {{ nowTimeLabel }}
          </div>
        </div>

        <!-- 右侧日期列区 -->
        <div
          ref="colsRef"
          class="tgrid__cols"
          :style="{ gridTemplateColumns: `repeat(${days.length}, minmax(0, 1fr))` }"
        >
          <!-- 非活跃淡底 + 整点/半点参考线 -->
          <div class="tgrid__bg-layers" aria-hidden="true">
            <div
              v-if="earlyExpanded"
              class="tgrid__offhours"
              :style="{ top: '0px', height: `${earlyOffHoursHeight}px` }"
            />
            <div
              v-if="lateExpanded"
              class="tgrid__offhours"
              :style="{
                top: `${lateOffHoursTop}px`,
                height: `${lateOffHoursHeight}px`,
              }"
            />
            <div
              v-for="tick in axisTicks.hourTicks"
              :key="`line-${tick.hour}`"
              class="tgrid__h-line"
              :class="{ 'is-boundary': tick.hour === ACTIVE_START_HOUR || tick.hour === ACTIVE_END_HOUR }"
              :style="{ top: `${tick.y}px` }"
            />
            <div
              v-for="tick in axisTicks.hourTicks"
              v-show="tick.hourHeightPx >= 44"
              :key="`half-${tick.hour}`"
              class="tgrid__half-line"
              :style="{ top: `${effectiveScale.minuteToY(tick.hour * 60 + 30)}px` }"
            />
          </div>

          <!-- 每一天列 -->
          <div
            v-for="(day, dayIdx) in days"
            :key="dayKey(day)"
            class="tgrid__col"
            :class="{
              'is-today-col': !isDay && isToday(day),
              'is-weekend-col': !isDay && (day.getDay() === 0 || day.getDay() === 6),
              'is-drop-target': dragPreview && dragPreview.dayIdx === dayIdx,
            }"
          >
            <!-- 当日日程卡片 -->
            <div
              v-for="item in layoutByDay[dayIdx]"
              :key="`${item.plan.id}-${dayIdx}`"
              class="tgrid__event-wrap"
              :class="{
                'is-stacked': item.hasVisualStackGap,
              }"
              :style="cardWrapperStyle(item)"
            >
              <ScheduleEventCard
                :plan="item.plan"
                :height-px="item.heightPx"
                :view-mode="viewMode"
                :is-dragging-origin="Boolean(drag?.activated && drag.plan.id === item.plan.id)"
                :is-selected="selectedPlanId === item.plan.id"
                :is-highlighted="highlightedPlanId === item.plan.id"
                :resizable="true"
                @open-detail="(e) => openCardDetail(item, e)"
                @right-drag-start="(e) => startDragSession('move', item, dayIdx, e)"
                @resize-start="(e, edge) => startDragSession(edge === 'top' ? 'resize-top' : 'resize-bottom', item, dayIdx, e)"
              />
            </div>

            <!-- 右键平移 / 左键上下边缘拉伸预览框（含精确起止锚点边界与显式时长胶囊） -->
            <div
              v-if="dragPreview && dragPreview.dayIdx === dayIdx"
              class="tgrid__ghost"
              :class="{
                'is-invalid': dragPreview.isInvalid,
                'is-fine': dragPreview.isFineMode,
                'is-compressed': dragPreview.isCompressedBand,
                'is-resize-top': dragPreview.mode === 'resize-top',
                'is-resize-bottom': dragPreview.mode === 'resize-bottom',
              }"
              :style="{
                top: `${dragPreview.topPx}px`,
                height: `${dragPreview.heightPx}px`,
                '--ghost-accent': dragPreview.palette.bar,
              }"
            >
              <!-- 压缩空闲区间内的真实时段高亮带，消除跨密度拖拽时的大小错觉 -->
              <span
                v-if="dragPreview.isCompressedBand"
                class="tgrid__ghost-span"
                :style="{ height: `${dragPreview.exactSpanPx}px` }"
                aria-hidden="true"
              />
              <!-- 顶部/底部精确时间锚点标线 -->
              <span class="tgrid__ghost-anchor tgrid__ghost-anchor--top" aria-hidden="true" />
              <span
                class="tgrid__ghost-anchor tgrid__ghost-anchor--bottom"
                :style="
                  dragPreview.isCompressedBand
                    ? { top: `${dragPreview.exactSpanPx}px`, bottom: 'auto' }
                    : undefined
                "
                aria-hidden="true"
              />

              <div
                class="tgrid__ghost-badge mono"
                :class="{
                  'is-below': dragPreview.badgeBelow,
                  'is-invalid': dragPreview.isInvalid,
                  'is-fine': dragPreview.isFineMode,
                }"
              >
                <span v-if="dragPreview.isFineMode" class="tgrid__ghost-fine-tag">微调</span>
                <span v-if="dragPreview.isFineMode" class="tgrid__ghost-sep" aria-hidden="true">·</span>
                <span>{{ dragPreview.timeLabel }}</span>
                <span v-if="dragPreview.warnText" class="tgrid__ghost-warn">
                  · {{ dragPreview.warnText }}
                </span>
              </div>
              <div class="tgrid__ghost-title">{{ dragPreview.title }}</div>
            </div>

            <!-- 当日时间线上的 DDL 虚线 + 暖琥珀旗标（z-index 恒高于卡片悬停层） -->
            <div
              v-for="group in deadlineGroupsByDay[dayIdx]"
              :key="group.key"
              class="tgrid__ddl-line"
              :class="[
                `is-edge-${group.edgeMode}`,
                {
                  'is-selected': isGroupSelected(group),
                  'is-highlighted': isGroupHighlighted(group),
                },
              ]"
              :style="{ top: `${group.topPx}px` }"
            >
              <span class="tgrid__ddl-rule" aria-hidden="true" />

              <!-- 单条 DDL 旗标 -->
              <button
                v-if="group.markers.length === 1"
                type="button"
                class="tgrid__ddl-flag"
                :title="`${group.timeLabel} 截止 · ${group.markers[0].title}（左键查看详情）`"
                @pointerdown.stop
                @contextmenu.prevent.stop
                @click="handleSingleDeadlineClick(group.markers[0], $event)"
              >
                <span class="tgrid__ddl-ico" aria-hidden="true">⚑</span>
                <span class="tgrid__ddl-time mono">{{ group.timeLabel }}</span>
                <span v-if="isDay" class="tgrid__ddl-kw">截止 ·</span>
                <span class="tgrid__ddl-title">{{ group.markers[0].title }}</span>
              </button>

              <!-- 同一时刻多条 DDL 合并旗标（稳定点击展开浮层） -->
              <button
                v-else
                type="button"
                class="tgrid__ddl-flag tgrid__ddl-flag--group"
                :class="{ 'is-open': openDdlGroupKey === group.key }"
                :title="`${group.timeLabel} 共 ${group.markers.length} 项截止，点击展开`"
                @pointerdown.stop
                @contextmenu.prevent.stop
                @click="toggleMergedDdlGroup(group, $event)"
              >
                <span class="tgrid__ddl-ico" aria-hidden="true">⚑</span>
                <span class="tgrid__ddl-time mono">{{ group.timeLabel }}</span>
                <span class="tgrid__ddl-title">· {{ group.markers.length }} 项截止 ▾</span>
              </button>
            </div>

            <!-- 当前时间指示线 -->
            <div
              v-if="dayIdx === todayIndex && isNowInVisibleRange"
              class="tgrid__now"
              :style="{ top: `${nowTopPx}px` }"
              aria-hidden="true"
            >
              <span class="tgrid__now-dot" />
              <span class="tgrid__now-line" />
            </div>
          </div>
        </div>
      </div>

      <!-- 底部夜间折叠/展开条 -->
      <button
        type="button"
        class="tgrid__fold-bar tgrid__fold-bar--bottom"
        :class="{ 'has-ddl': !lateExpanded && offHoursCounts.lateDdls > 0 }"
        @click="toggleLateSection"
      >
        <span class="tgrid__fold-chev" :class="{ 'is-open': lateExpanded }" aria-hidden="true">▾</span>
        <span v-if="!lateExpanded && offHoursCounts.lateDdls > 0" class="tgrid__fold-flag" aria-hidden="true">⚑</span>
        <span>{{ lateFoldLabel }}</span>
        <span v-if="isNowInHiddenLate" class="tgrid__fold-now mono">当前 {{ nowTimeLabel }}</span>
      </button>
    </div>

    <!-- 轻量交互可发现性底栏 -->
    <div v-if="isPreviewActive" class="tgrid__hint-foot tgrid__hint-foot--preview">
      <span>AI 排程内联预览（尚未落库）</span>
      <span class="tgrid__hint-dot" aria-hidden="true">·</span>
      <span>左键点击浅绿虚线块查看个性化 AI 排程说明</span>
      <span class="tgrid__hint-dot" aria-hidden="true">·</span>
      <span>悬停新位置可高亮对应原位置</span>
    </div>
    <div v-else class="tgrid__hint-foot">
      <span>左键查看详情</span>
      <span class="tgrid__hint-dot" aria-hidden="true">·</span>
      <span>按住右键拖动改期</span>
      <span class="tgrid__hint-dot" aria-hidden="true">·</span>
      <span>{{ isDay ? '左键拖动上下边缘调整时长（放慢可 1 分钟微调）' : '左键拖动上下边缘调整时长' }}</span>
    </div>

    <!-- 同一时刻合并 DDL 的点击展开浮层 -->
    <Teleport to="body">
      <div
        v-if="activeMergedDdlGroup"
        ref="ddlGroupDropRef"
        class="ddl-grp-pop"
        :style="{ top: `${ddlGroupPos.top}px`, left: `${ddlGroupPos.left}px` }"
        role="menu"
        @pointerdown.stop
      >
        <div class="ddl-grp-pop__head">
          {{ activeMergedDdlGroup.timeLabel }} 截止（{{ activeMergedDdlGroup.markers.length }} 项）
        </div>
        <ul class="ddl-grp-pop__list">
          <li v-for="m in activeMergedDdlGroup.markers" :key="m.id">
            <button
              type="button"
              class="ddl-grp-pop__item"
              @click="handleMergedDeadlinePick(m, $event)"
            >
              <span class="tgrid__ddl-ico" aria-hidden="true">⚑</span>
              <span class="ddl-grp-pop__time mono">{{ m.timeLabel }}</span>
              <span class="ddl-grp-pop__title">{{ m.title }}</span>
            </button>
          </li>
        </ul>
      </div>
    </Teleport>
  </div>
</template>

<style scoped>
.tgrid {
  display: flex;
  flex-direction: column;
  background: var(--paper, #ffffff);
}

.tgrid.is-dragging {
  user-select: none;
}

.tgrid__head {
  display: grid;
  grid-template-columns: 64px minmax(0, 1fr);
  border-bottom: 1px solid var(--line, #e6ecea);
  background: var(--paper, #ffffff);
  padding-right: 6px;
}

.tgrid__corner {
  display: flex;
  align-items: center;
  justify-content: center;
  font-size: 10.5px;
  color: var(--subtle, #94a3b8);
  border-right: 1px solid var(--line, #e6ecea);
}

.tgrid__head-cols {
  display: grid;
}

.tgrid__day-head {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  padding: 9px 6px;
  border: 0;
  border-left: 1px solid var(--line, #e6ecea);
  background: transparent;
  font-family: inherit;
  color: var(--ink-soft, #475569);
  cursor: default;
  transition: background-color 120ms ease;
}

.tgrid__day-head:first-child {
  border-left: 0;
}

.tgrid__day-head.is-clickable {
  cursor: pointer;
}

.tgrid__day-head.is-clickable:hover {
  background: var(--surface, #f8fafb);
}

.tgrid__day-head.is-weekend {
  color: var(--muted, #64748b);
}

.tgrid__day-head.is-today {
  background: #f6fbf9;
}

.tgrid__wday {
  font-size: 12px;
  font-weight: 500;
}

.tgrid__date-num {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 26px;
  height: 26px;
  padding: 0 5px;
  border-radius: 999px;
  font-size: 13.5px;
  font-weight: 600;
  color: var(--ink, #1e293b);
}

.tgrid__day-head.is-today .tgrid__wday {
  color: var(--pine, #1b6b5a);
  font-weight: 600;
}

.tgrid__day-head.is-today .tgrid__date-num {
  background: var(--pine, #1b6b5a);
  color: #ffffff;
}

.tgrid__scroll {
  max-height: clamp(500px, calc(100vh - 210px), 780px);
  overflow-y: auto;
  overflow-x: hidden;
  scrollbar-gutter: stable;
}

.tgrid__scroll::-webkit-scrollbar {
  width: 6px;
}

.tgrid__scroll::-webkit-scrollbar-thumb {
  background: #d5dfdc;
  border-radius: 999px;
}

.tgrid__fold-bar {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  width: 100%;
  height: 28px;
  padding: 0 12px;
  border: 0;
  background: #f8faf9;
  color: var(--muted, #64748b);
  font-family: inherit;
  font-size: 11.5px;
  font-weight: 500;
  cursor: pointer;
  transition: background-color 120ms ease, color 120ms ease;
}

.tgrid__fold-bar--top {
  border-bottom: 1px dashed var(--line-strong, #d5dfdc);
}

.tgrid__fold-bar--bottom {
  border-top: 1px dashed var(--line-strong, #d5dfdc);
}

.tgrid__fold-bar:hover {
  background: var(--pine-soft, #edf6f3);
  color: var(--pine, #1b6b5a);
}

.tgrid__fold-bar.has-ddl {
  background: #fffcf3;
  color: #92400e;
}

.tgrid__fold-bar.has-ddl:hover {
  background: #fef6df;
  color: #92400e;
}

.tgrid__fold-flag {
  color: #d99b26;
  font-size: 11px;
  line-height: 1;
}

.tgrid__fold-chev {
  display: inline-block;
  font-size: 11px;
  transition: transform 140ms ease;
}

.tgrid__fold-chev.is-open {
  transform: rotate(180deg);
}

.tgrid__fold-now {
  padding: 1px 6px;
  border-radius: 999px;
  background: var(--pine-soft, #edf6f3);
  border: 1px solid var(--pine-border, #cbe5dc);
  color: var(--pine, #1b6b5a);
  font-size: 10.5px;
  font-weight: 600;
}

.tgrid__canvas {
  position: relative;
  display: grid;
  grid-template-columns: 64px minmax(0, 1fr);
}

.tgrid__gutter {
  position: relative;
  border-right: 1px solid var(--line, #e6ecea);
  background: #fcfdfd;
}

.tgrid__hour-label {
  position: absolute;
  left: 0;
  right: 8px;
  transform: translateY(-50%);
  text-align: right;
  font-size: 11px;
  color: var(--subtle, #94a3b8);
  font-variant-numeric: tabular-nums;
  pointer-events: none;
}

.tgrid__hour-label.is-active-hour {
  color: #94a3b8;
}

.tgrid__hour-label.is-hidden {
  opacity: 0;
}

/* 日视图重点时间节点微标（日程起止时刻 & DDL 时刻） */
.tgrid__key-tick {
  position: absolute;
  right: 5px;
  z-index: 4;
  transform: translateY(-50%);
  display: inline-flex;
  align-items: center;
  gap: 3px;
  padding: 0.5px 5px;
  border-radius: 5px;
  font-size: 10.5px;
  font-weight: 600;
  line-height: 1.25;
  letter-spacing: -0.01em;
  font-variant-numeric: tabular-nums;
  pointer-events: none;
}

.tgrid__key-tick.is-edge-top {
  transform: translateY(1px);
}

.tgrid__key-tick.is-edge-bottom {
  transform: translateY(calc(-100% - 1px));
}

.tgrid__key-tick.is-event {
  background: #eef5f3;
  color: #164e43;
}

.tgrid__key-tick.is-event .tgrid__key-dot {
  width: 4px;
  height: 4px;
  border-radius: 999px;
  background: var(--pine, #1b6b5a);
}

.tgrid__key-tick.is-ddl {
  background: #fffbeb;
  border: 1px solid #f2d590;
  color: #b45309;
}

.tgrid__key-tick.is-ddl .tgrid__key-dot {
  width: 4px;
  height: 4px;
  border-radius: 999px;
  background: #d99b26;
}

.tgrid__now-pill {
  position: absolute;
  right: 5px;
  z-index: 12;
  transform: translateY(-50%);
  padding: 1.5px 6px;
  border-radius: 999px;
  background: var(--pine, #1b6b5a);
  color: #ffffff;
  font-size: 10.5px;
  font-weight: 600;
  line-height: 1.3;
  letter-spacing: -0.01em;
  font-variant-numeric: tabular-nums;
  box-shadow: 0 2px 6px rgba(27, 107, 90, 0.25);
  pointer-events: none;
}

.tgrid__cols {
  position: relative;
  display: grid;
}

.tgrid__bg-layers {
  position: absolute;
  inset: 0;
  pointer-events: none;
  z-index: 0;
}

.tgrid__offhours {
  position: absolute;
  left: 0;
  right: 0;
  background: rgba(241, 245, 249, 0.52);
}

.tgrid__h-line {
  position: absolute;
  left: 0;
  right: 0;
  border-top: 1px solid #edf2f0;
}

.tgrid__h-line.is-boundary {
  border-top-color: #d6e2de;
}

.tgrid__half-line {
  position: absolute;
  left: 0;
  right: 0;
  border-top: 1px dashed rgba(226, 234, 232, 0.62);
}

.tgrid__col {
  position: relative;
  z-index: 1;
  border-left: 1px solid var(--line, #e6ecea);
  transition: background-color 100ms ease;
}

.tgrid__col:first-child {
  border-left: 0;
}

.tgrid__col.is-weekend-col {
  background: rgba(248, 250, 251, 0.42);
}

.tgrid__col.is-today-col {
  background: #f6fbf9;
}

.tgrid__col.is-drop-target {
  background: rgba(27, 107, 90, 0.06);
}

.tgrid__event-wrap {
  position: absolute;
  z-index: 2;
}

/* 卡片悬停层严格保持在 DDL 旗标层（z-index: 16）之下，确保悬停日程绝不压盖 DDL */
.tgrid__event-wrap:hover {
  z-index: 12 !important;
}

.tgrid__event-wrap.is-stacked :deep(.sched-card) {
  box-shadow: 0 -2px 0 #ffffff, 0 1px 2px rgba(15, 35, 30, 0.06);
}

.tgrid__ghost {
  position: absolute;
  left: 4px;
  right: 4px;
  z-index: 20;
  border-radius: 8px;
  padding: 5px 9px;
  background: rgba(27, 107, 90, 0.14);
  border: 1.5px solid var(--ghost-accent, #1b6b5a);
  box-shadow: 0 8px 20px rgba(27, 107, 90, 0.16);
  pointer-events: none;
}

/* 跨压缩空闲区间拖拽时：外框改为轻量虚线承载标题，顶部实色带精准标出实际时段起止 */
.tgrid__ghost.is-compressed {
  background: rgba(255, 255, 255, 0.88);
  border-style: dashed;
  border-width: 1.5px;
  box-shadow: 0 6px 16px rgba(15, 35, 30, 0.11);
}

.tgrid__ghost-span {
  position: absolute;
  left: 0;
  right: 0;
  top: 0;
  border-radius: 6px 6px 2px 2px;
  background: rgba(27, 107, 90, 0.2);
}

.tgrid__ghost.is-invalid .tgrid__ghost-span {
  background: rgba(220, 38, 38, 0.18);
}

.tgrid__ghost-anchor {
  position: absolute;
  left: -1px;
  right: -1px;
  height: 2px;
  background: var(--ghost-accent, #1b6b5a);
  border-radius: 2px;
}

.tgrid__ghost-anchor--top {
  top: -1px;
}

.tgrid__ghost-anchor--bottom {
  bottom: -1px;
}

.tgrid__ghost-anchor--top::before,
.tgrid__ghost-anchor--bottom::before {
  content: '';
  position: absolute;
  left: -3px;
  top: 50%;
  width: 6px;
  height: 6px;
  border-radius: 999px;
  transform: translateY(-50%);
  background: var(--ghost-accent, #1b6b5a);
  box-shadow: 0 0 0 1.5px #ffffff;
}

.tgrid__ghost.is-resize-top .tgrid__ghost-anchor--top,
.tgrid__ghost.is-resize-bottom .tgrid__ghost-anchor--bottom {
  height: 3px;
  box-shadow: 0 0 0 2px rgba(27, 107, 90, 0.22);
}

.tgrid__ghost.is-fine {
  background: rgba(27, 107, 90, 0.18);
  box-shadow: 0 0 0 2px rgba(27, 107, 90, 0.2), 0 8px 22px rgba(27, 107, 90, 0.2);
}

.tgrid__ghost.is-fine.is-compressed {
  background: rgba(255, 255, 255, 0.92);
}

.tgrid__ghost.is-invalid {
  background: rgba(220, 38, 38, 0.11);
  border-color: #dc2626;
  box-shadow: 0 8px 20px rgba(220, 38, 38, 0.16);
}

.tgrid__ghost.is-invalid .tgrid__ghost-anchor,
.tgrid__ghost.is-invalid .tgrid__ghost-anchor::before {
  background: #dc2626;
}

.tgrid__ghost-badge {
  position: absolute;
  left: 0;
  bottom: calc(100% + 6px);
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 3px 8px;
  border-radius: 7px;
  background: #1e293b;
  color: #ffffff;
  font-size: 11px;
  font-weight: 600;
  white-space: nowrap;
  box-shadow: 0 4px 12px rgba(15, 23, 42, 0.22);
}

.tgrid__ghost-badge.is-fine {
  background: #145345;
  box-shadow: 0 4px 14px rgba(20, 83, 69, 0.32);
}

.tgrid__ghost-fine-tag {
  font-family: var(--font-ui);
  font-size: 10.5px;
  font-weight: 700;
  color: #a7f3d0;
}

.tgrid__ghost-sep {
  opacity: 0.6;
}

.tgrid__ghost-badge.is-below {
  bottom: auto;
  top: calc(100% + 6px);
}

.tgrid__ghost-badge.is-invalid {
  background: #dc2626;
}

.tgrid__ghost-warn {
  font-family: var(--font-ui);
  font-weight: 500;
}

.tgrid__ghost-title {
  position: relative;
  z-index: 1;
  font-size: 12px;
  font-weight: 600;
  color: var(--ink, #1e293b);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.tgrid__now {
  position: absolute;
  left: 0;
  right: 0;
  z-index: 11;
  display: flex;
  align-items: center;
  transform: translateY(-50%);
  pointer-events: none;
}

.tgrid__now-dot {
  width: 8px;
  height: 8px;
  margin-left: -4px;
  border-radius: 999px;
  background: var(--pine, #1b6b5a);
  box-shadow: 0 0 0 2px #ffffff;
  flex-shrink: 0;
}

.tgrid__now-line {
  flex: 1;
  height: 1.5px;
  background: var(--pine, #1b6b5a);
}

/* 时间轴 DDL 虚线与暖琥珀旗标（恒高于卡片 hover 层 z-index: 12，确保永远可见可点） */
.tgrid__ddl-line {
  position: absolute;
  left: 0;
  right: 0;
  z-index: 16;
  height: 0;
  pointer-events: none;
}

.tgrid__ddl-line:hover,
.tgrid__ddl-line.is-selected,
.tgrid__ddl-line.is-highlighted {
  z-index: 18;
}

.tgrid__ddl-rule {
  position: absolute;
  left: 0;
  right: 0;
  top: 0;
  border-top: 1.5px dashed #d99b26;
  opacity: 0.85;
}

.tgrid__ddl-flag {
  position: absolute;
  left: 4px;
  top: 0;
  transform: translateY(-50%);
  display: inline-flex;
  align-items: center;
  gap: 4px;
  max-width: calc(100% - 8px);
  height: 21px;
  padding: 0 7px;
  border-radius: 999px;
  border: 1px solid #f0cc7a;
  background: #fffbeb;
  color: #92400e;
  font-family: inherit;
  font-size: 11px;
  font-weight: 500;
  line-height: 1;
  box-shadow: 0 2px 6px rgba(180, 83, 9, 0.14), 0 0 0 1.5px #ffffff;
  cursor: pointer;
  pointer-events: auto;
  user-select: none;
  transition: background-color 120ms ease, border-color 120ms ease, box-shadow 140ms ease;
}

.tgrid.is-day .tgrid__ddl-flag {
  height: 23px;
  padding: 0 9px;
  font-size: 11.5px;
}

.tgrid__ddl-line.is-edge-top .tgrid__ddl-flag {
  transform: translateY(2px);
}

.tgrid__ddl-line.is-edge-bottom .tgrid__ddl-flag {
  transform: translateY(calc(-100% - 2px));
}

.tgrid__ddl-flag:hover,
.tgrid__ddl-flag.is-open,
.tgrid__ddl-line.is-selected .tgrid__ddl-flag {
  background: #fef3c7;
  border-color: #d99b26;
  box-shadow: 0 3px 10px rgba(180, 83, 9, 0.22), 0 0 0 2px #ffffff;
}

.tgrid__ddl-line.is-highlighted .tgrid__ddl-rule {
  border-top-width: 2px;
  border-top-color: #b45309;
  opacity: 1;
}

.tgrid__ddl-line.is-highlighted .tgrid__ddl-flag {
  background: #fef3c7;
  border-color: #b45309;
  animation: ddlFlagPulse 0.9s ease-in-out 2;
}

@keyframes ddlFlagPulse {
  0%,
  100% {
    box-shadow: 0 0 0 2px rgba(217, 155, 38, 0.25), 0 0 0 1.5px #ffffff;
  }
  50% {
    box-shadow: 0 0 0 6px rgba(217, 155, 38, 0.42), 0 0 0 1.5px #ffffff;
  }
}

.tgrid__ddl-ico {
  color: #d99b26;
  font-size: 10.5px;
  flex-shrink: 0;
}

.tgrid__ddl-time {
  flex-shrink: 0;
  font-weight: 700;
  color: #b45309;
  font-variant-numeric: tabular-nums;
}

.tgrid__ddl-kw {
  flex-shrink: 0;
  font-weight: 600;
  color: #b45309;
}

.tgrid__ddl-title {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-weight: 600;
  color: #78350f;
}

.ddl-grp-pop {
  position: fixed;
  z-index: 2040;
  width: 276px;
  max-width: calc(100vw - 24px);
  padding: 10px 12px;
  border-radius: 12px;
  border: 1px solid var(--line-strong, #d5dfdc);
  background: var(--paper, #ffffff);
  box-shadow: 0 14px 32px rgba(15, 35, 30, 0.14), 0 2px 6px rgba(15, 35, 30, 0.06);
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.ddl-grp-pop__head {
  padding-bottom: 5px;
  border-bottom: 1px solid var(--line, #e6ecea);
  font-size: 12px;
  font-weight: 600;
  color: var(--ink, #1e293b);
}

.ddl-grp-pop__list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 4px;
  max-height: 240px;
  overflow-y: auto;
}

.ddl-grp-pop__item {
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

.ddl-grp-pop__item:hover {
  background: #fffbeb;
  border-color: #f2d590;
}

.ddl-grp-pop__time {
  flex-shrink: 0;
  font-size: 11.5px;
  font-weight: 600;
  color: #b45309;
  font-variant-numeric: tabular-nums;
}

.ddl-grp-pop__title {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-weight: 500;
}

.tgrid__event-wrap.is-origin-highlight {
  z-index: 11 !important;
}

.tgrid__event-wrap--preview {
  pointer-events: auto;
}

.tgrid__hint-foot {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: flex-end;
  gap: 6px;
  padding: 7px 14px;
  border-top: 1px solid var(--line, #e6ecea);
  background: #fafcfb;
  font-size: 11.5px;
  color: var(--muted, #64748b);
}

.tgrid__hint-foot--preview {
  background: #f3faf7;
  color: var(--pine-deep, #145346);
  border-top-color: var(--pine-border, #cbe5dc);
}

.tgrid__hint-dot {
  opacity: 0.55;
}
</style>
