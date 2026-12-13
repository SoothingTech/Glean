import { computed, onBeforeUnmount, ref, type ComputedRef, type Ref } from 'vue'
import { ElMessage } from 'element-plus'
import type { PlanItem } from '@/types/api'
import {
  ACTIVE_END_HOUR,
  ACTIVE_START_HOUR,
  clampNumber,
  dateAtMinutes,
  formatDragTargetLabel,
  formatHm,
  MANUAL_END_MINUTES,
  MANUAL_START_MINUTES,
  MAX_PLAN_MINUTES,
  MIN_DAY_RESIZE_MINUTES,
  MIN_RESIZE_MINUTES,
  snapMinutes,
  SNAP_MINUTES,
} from '@/utils/scheduleDates'
import type { ElasticTimeScale } from '@/utils/scheduleElasticScale'
import { getCategoryPalette, type CategoryPalette } from '@/utils/scheduleMeta'

export type ScheduleDragMode = 'move' | 'resize-top' | 'resize-bottom'

export interface DragTargetItem {
  plan: PlanItem
  startMin: number
  endMin: number
}

export interface DragSession {
  mode: ScheduleDragMode
  plan: PlanItem
  startClientX: number
  startClientY: number
  grabOffsetMin: number
  origDayIdx: number
  origStartMin: number
  origEndMin: number
  durationMin: number
  activated: boolean
  targetDayIdx: number
  targetStartMin: number
  targetEndMin: number
  // 日视图速度自适应阻尼微调状态
  fineMode: boolean
  emaSpeed: number
  lastClientY: number
  lastMoveTs: number
  slowSinceTs: number | null
  fineAnchorClientY: number
  fineAnchorScrollTop: number
  fineAnchorMin: number
}

export interface ScheduleDragPreview {
  mode: ScheduleDragMode
  dayIdx: number
  topPx: number
  heightPx: number
  /** 当前目标起止时间在锁定弹性轴上的真实像素跨度，用于清晰标出压缩区间的起止锚点 */
  exactSpanPx: number
  isCompressedBand: boolean
  startDate: Date
  endDate: Date
  durationMin: number
  timeLabel: string
  isFineMode: boolean
  isInvalid: boolean
  warnText: string
  palette: CategoryPalette
  title: string
  badgeBelow: boolean
}

export interface UseScheduleDragOptions {
  isDay: ComputedRef<boolean>
  days: ComputedRef<Date[]>
  plans: ComputedRef<PlanItem[]>
  busy: ComputedRef<boolean>
  disabled?: ComputedRef<boolean>
  scrollRef: Ref<HTMLElement | null>
  colsRef: Ref<HTMLElement | null>
  liveScale: ComputedRef<ElasticTimeScale>
  effectiveScale: ComputedRef<ElasticTimeScale>
  lockedScale: Ref<ElasticTimeScale | null>
  earlyExpanded: ComputedRef<boolean>
  lateExpanded: ComputedRef<boolean>
  expandOffHours: (which: 'early' | 'late') => void
  onBeforeStart?: () => void
  onCommitMove: (plan: PlanItem, start: Date, end: Date, mode: ScheduleDragMode) => void
}

const MOVE_THRESHOLD_PX = 4
const RESIZE_THRESHOLD_PX = 3
/** 日视图速度自适应阻尼微调阈值 */
const FINE_ENTER_SPEED = 0.12 // px/ms，放慢低于此速率稳定后进入 1 分钟微调态
const FINE_EXIT_SPEED = 0.22 // px/ms，加速超过此速率平滑切回 15 分钟粗调
const FINE_ENTER_DWELL_MS = 145
const FINE_PX_PER_MINUTE = 3

function getActiveEdgeMinute(session: DragSession): number {
  return session.mode === 'resize-bottom' ? session.targetEndMin : session.targetStartMin
}

/**
 * 日程拖拽改期与上下边缘拉伸 Composable：
 * - 按键职责严格分离：右键仅触发平移改期（move），左键仅触发上下边缘拉伸（resize-top / resize-bottom）；
 * - 拖拽/拉伸期间锁定弹性坐标系，防止网格跳动；
 * - 周视图保持 15 分钟粗调；日视图启用速度自适应阻尼微调（精确到 1 分钟）；
 * - 内置边缘自动滚屏与 Windows 延迟右键菜单拦截。
 */
export function useScheduleDrag(options: UseScheduleDragOptions) {
  const drag = ref<DragSession | null>(null)
  let autoScrollRaf: number | null = null
  let lastPointerY = 0
  let contextMenuReleaseTimer: ReturnType<typeof setTimeout> | null = null
  let fineDwellTimer: ReturnType<typeof setTimeout> | null = null
  let suppressClickUntil = 0

  function shouldSuppressCardClick(): boolean {
    return performance.now() < suppressClickUntil
  }

  function clearFineDwellTimer() {
    if (fineDwellTimer) {
      clearTimeout(fineDwellTimer)
      fineDwellTimer = null
    }
  }

  function armFineDwellTimer() {
    clearFineDwellTimer()
    if (!options.isDay.value) return
    fineDwellTimer = setTimeout(() => {
      fineDwellTimer = null
      const s = drag.value
      if (!s || !s.activated || s.fineMode || !options.isDay.value) return
      s.fineMode = true
      s.fineAnchorClientY = s.lastClientY
      s.fineAnchorScrollTop = options.scrollRef.value?.scrollTop ?? 0
      s.fineAnchorMin = getActiveEdgeMinute(s)
    }, FINE_ENTER_DWELL_MS)
  }

  function blockContextMenu(event: Event) {
    event.preventDefault()
    event.stopPropagation()
  }

  function armContextMenuBlocker() {
    if (contextMenuReleaseTimer) {
      clearTimeout(contextMenuReleaseTimer)
      contextMenuReleaseTimer = null
    }
    window.addEventListener('contextmenu', blockContextMenu, true)
  }

  function scheduleReleaseContextMenuBlocker() {
    if (contextMenuReleaseTimer) clearTimeout(contextMenuReleaseTimer)
    // Windows 下 contextmenu 常在右键 pointerup 后数毫秒触发，延迟 200ms 解除拦截确保绝不弹出菜单
    contextMenuReleaseTimer = setTimeout(() => {
      window.removeEventListener('contextmenu', blockContextMenu, true)
      contextMenuReleaseTimer = null
    }, 200)
  }

  function stopAutoScroll() {
    if (autoScrollRaf !== null) {
      cancelAnimationFrame(autoScrollRaf)
      autoScrollRaf = null
    }
  }

  function stepAutoScroll() {
    const session = drag.value
    const scroller = options.scrollRef.value
    if (!session || !session.activated || !scroller) {
      autoScrollRaf = null
      return
    }
    const rect = scroller.getBoundingClientRect()
    const edge = 46
    let delta = 0
    if (lastPointerY < rect.top + edge) {
      delta = -Math.ceil(((rect.top + edge - lastPointerY) / edge) * 10)
    } else if (lastPointerY > rect.bottom - edge) {
      delta = Math.ceil(((lastPointerY - (rect.bottom - edge)) / edge) * 10)
    }
    if (delta !== 0) {
      scroller.scrollTop += delta
    }
    autoScrollRaf = requestAnimationFrame(stepAutoScroll)
  }

  function findOverlappingPlan(plan: PlanItem, targetStart: Date, targetEnd: Date): PlanItem | null {
    for (const other of options.plans.value) {
      if (other.id === plan.id || other.taskId === plan.taskId) continue
      const os = new Date(other.start)
      const oe = new Date(other.end)
      if (Number.isNaN(os.getTime()) || Number.isNaN(oe.getTime())) continue
      if (targetStart < oe && targetEnd > os) {
        return other
      }
    }
    return null
  }

  const dragPreview = computed<ScheduleDragPreview | null>(() => {
    const s = drag.value
    if (!s || !s.activated) return null
    const targetDay = options.days.value[s.targetDayIdx]
    if (!targetDay) return null

    const startDate = dateAtMinutes(targetDay, s.targetStartMin)
    const endDate = dateAtMinutes(targetDay, s.targetEndMin)
    const conflict = findOverlappingPlan(s.plan, startDate, endDate)
    const isPast = startDate.getTime() < Date.now() - 60_000
    const isInvalid = Boolean(conflict) || isPast
    const palette = getCategoryPalette(s.plan.taskType, s.plan.taskTypeLabel)

    let warnText = ''
    if (conflict) {
      const t = conflict.title?.trim() || '已有日程'
      warnText = `与「${t.length > 10 ? t.slice(0, 10) + '…' : t}」重叠`
    } else if (isPast) {
      warnText = '不能调整到过去'
    }

    const scale = options.effectiveScale.value
    const topPx = scale.minuteToY(s.targetStartMin)
    const endPx = scale.minuteToY(s.targetEndMin)
    const exactSpanPx = Math.max(3, endPx - topPx)
    const isResize = s.mode !== 'move'
    const minPreviewH = isResize
      ? options.isDay.value
        ? 26
        : 20
      : options.isDay.value
        ? 38
        : 24
    const heightPx = Math.max(minPreviewH, exactSpanPx)
    const isCompressedBand = exactSpanPx < heightPx - 4
    const durationMin = Math.max(1, Math.round(s.targetEndMin - s.targetStartMin))

    // 平移态与拉伸态均显式展示时长，让用户明确感知时长保持不变或实时拉伸变化
    const timeLabel =
      isResize || options.isDay.value
        ? `${formatHm(startDate)}–${formatHm(endDate)} · ${durationMin}分钟`
        : `${formatDragTargetLabel(startDate, endDate, false)} · ${durationMin}分钟`

    return {
      mode: s.mode,
      dayIdx: s.targetDayIdx,
      topPx,
      heightPx,
      exactSpanPx,
      isCompressedBand,
      startDate,
      endDate,
      durationMin,
      timeLabel,
      isFineMode: s.fineMode,
      isInvalid,
      warnText,
      palette,
      title: s.plan.title?.trim() || '未命名日程',
      badgeBelow: topPx < 36,
    }
  })

  function startDragSession(
    mode: ScheduleDragMode,
    item: DragTargetItem,
    dayIdx: number,
    event: PointerEvent,
  ) {
    if (options.busy.value || options.disabled?.value) return
    // 严格分离按键职责：move 仅响应右键，上下边缘 resize 仅响应左键
    if (mode === 'move' && event.button !== 2) return
    if ((mode === 'resize-top' || mode === 'resize-bottom') && event.button !== 0) return

    event.preventDefault()
    options.onBeforeStart?.()
    if (event.button === 2) {
      armContextMenuBlocker()
    }

    // 锁定当前弹性时间轴，拖拽/拉伸期间绝不因预览移动引发画面跳动
    options.lockedScale.value = options.liveScale.value
    const scale = options.lockedScale.value

    const colsRect = options.colsRef.value?.getBoundingClientRect()
    const pointerMin = colsRect ? scale.yToMinute(event.clientY - colsRect.top) : item.startMin
    const durationMin = Math.max(1, Math.round(item.endMin - item.startMin))
    const nowTs = performance.now()

    // 平移抓手严格夹紧在 [0, durationMin]，杜绝短卡片跳偏
    const grabOffsetMin =
      mode === 'move' ? clampNumber(pointerMin - item.startMin, 0, durationMin) : 0

    drag.value = {
      mode,
      plan: item.plan,
      startClientX: event.clientX,
      startClientY: event.clientY,
      grabOffsetMin,
      origDayIdx: dayIdx,
      origStartMin: item.startMin,
      origEndMin: item.endMin,
      durationMin,
      activated: false,
      targetDayIdx: dayIdx,
      targetStartMin: item.startMin,
      targetEndMin: item.endMin,
      fineMode: false,
      emaSpeed: 0,
      lastClientY: event.clientY,
      lastMoveTs: nowTs,
      slowSinceTs: null,
      fineAnchorClientY: event.clientY,
      fineAnchorScrollTop: options.scrollRef.value?.scrollTop ?? 0,
      fineAnchorMin: mode === 'resize-bottom' ? item.endMin : item.startMin,
    }

    window.addEventListener('pointermove', onPointerMove)
    window.addEventListener('pointerup', onPointerUp)
    window.addEventListener('pointercancel', cancelDrag)
  }

  function resetFineModeAfterScaleExpand() {
    if (!drag.value) return
    drag.value.fineMode = false
    drag.value.slowSinceTs = null
    clearFineDwellTimer()
  }

  function onPointerMove(event: PointerEvent) {
    const s = drag.value
    if (!s) return
    lastPointerY = event.clientY
    const nowTs = performance.now()

    if (!s.activated) {
      const movedEnough =
        s.mode === 'move'
          ? Math.hypot(event.clientX - s.startClientX, event.clientY - s.startClientY) >=
            MOVE_THRESHOLD_PX
          : Math.abs(event.clientY - s.startClientY) >= RESIZE_THRESHOLD_PX
      if (!movedEnough) return

      s.activated = true
      s.lastClientY = event.clientY
      s.lastMoveTs = nowTs
      s.slowSinceTs = null
      document.body.style.cursor = s.mode === 'move' ? 'grabbing' : 'ns-resize'
      if (autoScrollRaf === null) {
        autoScrollRaf = requestAnimationFrame(stepAutoScroll)
      }
      armFineDwellTimer()
    }

    const colsRect = options.colsRef.value?.getBoundingClientRect()
    const scroller = options.scrollRef.value
    if (!colsRect) return

    const rawMin = options.effectiveScale.value.yToMinute(event.clientY - colsRect.top)

    // 靠近顶/底边界时自动展开清晨（平移或拉上边缘）与夜间（平移或拉下边缘）
    if (scroller) {
      const sRect = scroller.getBoundingClientRect()
      if (
        (s.mode === 'move' || s.mode === 'resize-top') &&
        !options.earlyExpanded.value &&
        (event.clientY < sRect.top + 42 ||
          (s.mode === 'move' ? rawMin - s.grabOffsetMin : rawMin) < ACTIVE_START_HOUR * 60)
      ) {
        options.expandOffHours('early')
        resetFineModeAfterScaleExpand()
      }
      if (
        (s.mode === 'move' || s.mode === 'resize-bottom') &&
        !options.lateExpanded.value &&
        (event.clientY > sRect.bottom - 42 || rawMin > ACTIVE_END_HOUR * 60 - 10)
      ) {
        options.expandOffHours('late')
        resetFineModeAfterScaleExpand()
      }
    }

    const mappedMin = options.effectiveScale.value.yToMinute(event.clientY - colsRect.top)

    // 速度自适应阻尼状态机（仅日视图启用 1 分钟微调；周视图固定 15 分钟粗调）
    if (options.isDay.value) {
      const dt = Math.max(1, nowTs - s.lastMoveTs)
      const instSpeed = Math.abs(event.clientY - s.lastClientY) / dt
      s.emaSpeed = dt > 120 ? instSpeed : 0.4 * instSpeed + 0.6 * s.emaSpeed
      s.lastClientY = event.clientY
      s.lastMoveTs = nowTs

      if (!s.fineMode) {
        if (s.emaSpeed < FINE_ENTER_SPEED) {
          if (s.slowSinceTs === null) s.slowSinceTs = nowTs
          if (nowTs - s.slowSinceTs >= FINE_ENTER_DWELL_MS) {
            s.fineMode = true
            s.fineAnchorClientY = event.clientY
            s.fineAnchorScrollTop = scroller?.scrollTop ?? 0
            s.fineAnchorMin = getActiveEdgeMinute(s)
            clearFineDwellTimer()
          } else {
            armFineDwellTimer()
          }
        } else {
          s.slowSinceTs = null
          armFineDwellTimer()
        }
      } else if (s.emaSpeed > FINE_EXIT_SPEED && instSpeed > 0.2) {
        // 指针再次加速移动，平滑切回 15 分钟粗调
        s.fineMode = false
        s.slowSinceTs = null
        armFineDwellTimer()
      }
    }

    const minDur = options.isDay.value ? MIN_DAY_RESIZE_MINUTES : MIN_RESIZE_MINUTES

    if (s.mode === 'move') {
      const colWidth = colsRect.width / Math.max(1, options.days.value.length)
      const rawCol = Math.floor((event.clientX - colsRect.left) / colWidth)
      s.targetDayIdx = clampNumber(rawCol, 0, options.days.value.length - 1)

      const maxStart = Math.max(MANUAL_START_MINUTES, MANUAL_END_MINUTES - s.durationMin)
      if (options.isDay.value && s.fineMode) {
        const dy =
          event.clientY - s.fineAnchorClientY + ((scroller?.scrollTop ?? 0) - s.fineAnchorScrollTop)
        const deltaMin = Math.round(dy / FINE_PX_PER_MINUTE)
        s.targetStartMin = clampNumber(s.fineAnchorMin + deltaMin, MANUAL_START_MINUTES, maxStart)
      } else {
        const snapped = snapMinutes(mappedMin - s.grabOffsetMin, SNAP_MINUTES)
        s.targetStartMin = clampNumber(snapped, MANUAL_START_MINUTES, maxStart)
      }
      // 平移模式严格锁定原始时长不变
      s.targetEndMin = s.targetStartMin + s.durationMin
    } else if (s.mode === 'resize-top') {
      // 拉上边缘：严格锁定 origEndMin 不变，仅调整开始时间
      const minStart = Math.max(MANUAL_START_MINUTES, s.origEndMin - MAX_PLAN_MINUTES)
      const maxStart = Math.max(minStart, s.origEndMin - minDur)
      if (options.isDay.value && s.fineMode) {
        const dy =
          event.clientY - s.fineAnchorClientY + ((scroller?.scrollTop ?? 0) - s.fineAnchorScrollTop)
        const deltaMin = Math.round(dy / FINE_PX_PER_MINUTE)
        s.targetStartMin = clampNumber(s.fineAnchorMin + deltaMin, minStart, maxStart)
      } else {
        const snappedStart = snapMinutes(mappedMin, SNAP_MINUTES)
        s.targetStartMin = clampNumber(snappedStart, minStart, maxStart)
      }
      s.targetEndMin = s.origEndMin
    } else {
      // 拉下边缘：严格锁定 origStartMin 不变，仅调整结束时间
      const minEnd = s.origStartMin + minDur
      const maxEnd = Math.max(minEnd, Math.min(s.origStartMin + MAX_PLAN_MINUTES, MANUAL_END_MINUTES))
      if (options.isDay.value && s.fineMode) {
        const dy =
          event.clientY - s.fineAnchorClientY + ((scroller?.scrollTop ?? 0) - s.fineAnchorScrollTop)
        const deltaMin = Math.round(dy / FINE_PX_PER_MINUTE)
        s.targetEndMin = clampNumber(s.fineAnchorMin + deltaMin, minEnd, maxEnd)
      } else {
        const snappedEnd = snapMinutes(mappedMin, SNAP_MINUTES)
        s.targetEndMin = clampNumber(snappedEnd, minEnd, maxEnd)
      }
      s.targetStartMin = s.origStartMin
    }
  }

  function cleanupDragListeners() {
    clearFineDwellTimer()
    stopAutoScroll()
    options.lockedScale.value = null
    document.body.style.cursor = ''
    window.removeEventListener('pointermove', onPointerMove)
    window.removeEventListener('pointerup', onPointerUp)
    window.removeEventListener('pointercancel', cancelDrag)
    scheduleReleaseContextMenuBlocker()
  }

  function cancelDrag() {
    cleanupDragListeners()
    drag.value = null
  }

  function onPointerUp() {
    const s = drag.value
    const preview = dragPreview.value
    // 左键拉伸（或轻触边缘热区）释放后若指针落在卡片主体内，浏览器会紧随触发 click；短暂抑制防止误弹详情
    if (s && s.mode !== 'move') {
      suppressClickUntil = performance.now() + 120
    }
    cleanupDragListeners()
    drag.value = null
    if (!s || !s.activated || !preview) return

    const changed =
      s.targetDayIdx !== s.origDayIdx ||
      Math.abs(s.targetStartMin - s.origStartMin) >= 1 ||
      Math.abs(s.targetEndMin - s.origEndMin) >= 1

    if (!changed) return

    if (preview.isInvalid) {
      ElMessage.warning(preview.warnText || '该时段不可调整，已恢复原位置')
      return
    }

    options.onCommitMove(s.plan, preview.startDate, preview.endDate, s.mode)
  }

  onBeforeUnmount(() => {
    cancelDrag()
    if (contextMenuReleaseTimer) clearTimeout(contextMenuReleaseTimer)
    window.removeEventListener('contextmenu', blockContextMenu, true)
  })

  return {
    drag,
    dragPreview,
    startDragSession,
    cancelDrag,
    shouldSuppressCardClick,
  }
}
