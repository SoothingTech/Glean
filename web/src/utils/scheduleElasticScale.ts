import { clampNumber, pad2 } from './scheduleDates'

export interface ElasticIntervalInput {
  startMin: number
  endMin: number
}

export interface ElasticDdlInput {
  minutes: number
}

export interface ElasticSegment {
  startMin: number
  endMin: number
  startY: number
  endY: number
  kind: 'idle' | 'busy' | 'gap' | 'ddl-pad'
}

export interface ElasticTimeScale {
  startMin: number
  endMin: number
  totalHeight: number
  segments: ElasticSegment[]
  minuteToY(minute: number): number
  yToMinute(y: number): number
}

export interface DayElasticOptions {
  /** 空闲时段压缩倍率（默认 32px / 小时） */
  idlePxPerHour?: number
  /** 有日程覆盖的基础纵向倍率（默认 68px / 小时） */
  busyPxPerHour?: number
  /** 单个日程在其真实分钟区间内的最小自然可读高度（默认 64px） */
  minEventPx?: number
  /** 相邻短日程间极短空隙（如 5 分钟）的最小视觉缝隙（默认 10px） */
  minShortGapPx?: number
  /** DDL 时刻前后与临近日程之间的最小留白高度（默认 18px） */
  minDdlClearancePx?: number
  /** 同一日内两条未合并 DDL 之间的最小视觉间距（默认 28px） */
  minDdlPairGapPx?: number
}

export interface WeekElasticOptions {
  /** 全周 7 天均无安排与 DDL 的空小时高度（默认 38px） */
  emptyHourPx?: number
  /** 常规有安排小时高度（默认 52px） */
  normalHourPx?: number
  /** 密集短日程 / 临近 DDL 小时的最大弹性高度（默认 112px） */
  maxDenseHourPx?: number
  /** 周视图短卡片最小高度（用于反推密集小时所需高度，默认 24px） */
  minCardPx?: number
}

export interface AxisKeyPointInput {
  minutes: number
  kind: 'event-start' | 'event-end' | 'ddl'
}

export interface AxisHourTick {
  hour: number
  y: number
  label: string
  hidden: boolean
  hourHeightPx: number
}

export interface AxisKeyTick {
  key: string
  minutes: number
  y: number
  labelY: number
  label: string
  kind: 'event' | 'ddl'
  edge: 'top' | 'middle' | 'bottom'
}

function createScaleFromSegments(
  startMin: number,
  endMin: number,
  segments: ElasticSegment[],
): ElasticTimeScale {
  const totalHeight = segments.length > 0 ? segments[segments.length - 1].endY : 0

  const minuteToY = (minute: number): number => {
    if (segments.length === 0) return 0
    if (minute <= startMin) return 0
    if (minute >= endMin) return totalHeight

    let lo = 0
    let hi = segments.length - 1
    while (lo <= hi) {
      const mid = (lo + hi) >>> 1
      const seg = segments[mid]
      if (minute < seg.startMin) {
        hi = mid - 1
      } else if (minute > seg.endMin) {
        lo = mid + 1
      } else {
        const spanMin = seg.endMin - seg.startMin
        if (spanMin <= 0) return seg.startY
        const ratio = (minute - seg.startMin) / spanMin
        return seg.startY + ratio * (seg.endY - seg.startY)
      }
    }
    return totalHeight
  }

  const yToMinute = (y: number): number => {
    if (segments.length === 0) return startMin
    if (y <= 0) return startMin
    if (y >= totalHeight) return endMin

    let lo = 0
    let hi = segments.length - 1
    while (lo <= hi) {
      const mid = (lo + hi) >>> 1
      const seg = segments[mid]
      if (y < seg.startY) {
        hi = mid - 1
      } else if (y > seg.endY) {
        lo = mid + 1
      } else {
        const spanY = seg.endY - seg.startY
        if (spanY <= 0) return seg.startMin
        const ratio = (y - seg.startY) / spanY
        return seg.startMin + ratio * (seg.endMin - seg.startMin)
      }
    }
    return endMin
  }

  return {
    startMin,
    endMin,
    totalHeight,
    segments,
    minuteToY,
    yToMinute,
  }
}

/**
 * 日视图分钟级分段线性弹性时间轴：
 * - 空闲时段压缩（约 32px/h），减少大片空白；
 * - 有日程覆盖区间动态拉长，使每张卡片在其真实起止分钟区间内即满足 >= 64px 可读高度，根治短卡片硬顶下移；
 * - 相邻日程间的短空隙保留 10px 清晰缝隙，DDL 时刻周围保留清晰防压盖留白；
 * - 严格单调递增，提供精确双向映射 minuteToY / yToMinute。
 */
export function buildElasticTimeScale(
  events: ElasticIntervalInput[],
  ddls: ElasticDdlInput[],
  startMin: number,
  endMin: number,
  options: DayElasticOptions = {},
): ElasticTimeScale {
  const safeStart = Math.min(startMin, endMin)
  const safeEnd = Math.max(startMin, endMin)
  if (safeEnd <= safeStart) {
    return createScaleFromSegments(safeStart, safeStart, [])
  }

  const idlePxPerMin = (options.idlePxPerHour ?? 32) / 60
  const busyPxPerMin = (options.busyPxPerHour ?? 68) / 60
  const minEventPx = options.minEventPx ?? 64
  const minShortGapPx = options.minShortGapPx ?? 10
  const minDdlClearancePx = options.minDdlClearancePx ?? 18
  const minDdlPairGapPx = options.minDdlPairGapPx ?? 28

  const clippedEvents: Array<{ startMin: number; endMin: number }> = []
  for (const ev of events) {
    const s = clampNumber(ev.startMin, safeStart, safeEnd)
    const e = clampNumber(ev.endMin, safeStart, safeEnd)
    if (e - s >= 0.5) {
      clippedEvents.push({ startMin: s, endMin: e })
    }
  }

  const ddlMins = Array.from(
    new Set(
      ddls
        .map((d) => Math.round(d.minutes))
        .filter((m) => m >= safeStart && m <= safeEnd),
    ),
  ).sort((a, b) => a - b)
  const ddlSet = new Set(ddlMins)

  const eventStarts = new Set<number>()
  const eventEnds = new Set<number>()
  for (const ev of clippedEvents) {
    eventStarts.add(ev.startMin)
    eventEnds.add(ev.endMin)
  }

  // 收集全部切分节点：起止边界 + 整点刻度 + 日程起止 + DDL 时刻
  const knotSet = new Set<number>([safeStart, safeEnd])
  const firstHour = Math.ceil(safeStart / 60)
  const lastHour = Math.floor(safeEnd / 60)
  for (let h = firstHour; h <= lastHour; h++) {
    knotSet.add(h * 60)
  }
  for (const ev of clippedEvents) {
    knotSet.add(ev.startMin)
    knotSet.add(ev.endMin)
  }
  for (const m of ddlMins) {
    knotSet.add(m)
  }

  const knots = Array.from(knotSet).sort((a, b) => a - b)

  interface RawSegment {
    startMin: number
    endMin: number
    height: number
    kind: ElasticSegment['kind']
    hasEvent: boolean
  }

  const rawSegments: RawSegment[] = []
  for (let i = 0; i < knots.length - 1; i++) {
    const a = knots[i]
    const b = knots[i + 1]
    const len = b - a
    if (len <= 0) continue

    const mid = (a + b) / 2
    const hasEvent = clippedEvents.some((ev) => ev.startMin <= mid && ev.endMin >= mid)

    let height: number
    let kind: ElasticSegment['kind']

    if (hasEvent) {
      height = Math.max(2, len * busyPxPerMin)
      kind = 'busy'
    } else {
      height = Math.max(1.5, len * idlePxPerMin)
      kind = 'idle'

      const leftIsDdl = ddlSet.has(a)
      const rightIsDdl = ddlSet.has(b)
      const leftTouchesEvent = eventEnds.has(a)
      const rightTouchesEvent = eventStarts.has(b)

      // 1) 两条未合并 DDL 之间保持清晰垂直间距（防止 23px 旗标互相碰撞）
      if (leftIsDdl && rightIsDdl && len > 10) {
        height = Math.max(height, minDdlPairGapPx)
        kind = 'ddl-pad'
      } else if (leftIsDdl || rightIsDdl) {
        // 2) DDL 前后留白：邻接日程或位于边界附近时保证旗标不压盖日程卡片
        const nearBoundary = a === safeStart || b === safeEnd
        if (leftTouchesEvent || rightTouchesEvent || len <= 30 || nearBoundary) {
          height = Math.max(height, minDdlClearancePx)
          kind = 'ddl-pad'
        }
      } else if (leftTouchesEvent && rightTouchesEvent && len <= 20) {
        // 3) 相邻日程间极短空隙（如 5–15 分钟）保留 10–12px 视觉缝隙
        const minGap = len <= 10 ? minShortGapPx : Math.max(minShortGapPx, 12)
        height = Math.max(height, minGap)
        kind = 'gap'
      }
    }

    rawSegments.push({ startMin: a, endMin: b, height, kind, hasEvent })
  }

  // 按持续时长升序为每个日程保证其真实起止区间内的自然最小高度 >= minEventPx
  const eventsByDuration = [...clippedEvents].sort(
    (a, b) => a.endMin - a.startMin - (b.endMin - b.startMin),
  )

  for (const ev of eventsByDuration) {
    const covered = rawSegments.filter(
      (seg) => seg.startMin >= ev.startMin - 1e-6 && seg.endMin <= ev.endMin + 1e-6,
    )
    if (covered.length === 0) continue

    const currentH = covered.reduce((sum, seg) => sum + seg.height, 0)
    // 若日程起止边缘紧贴 DDL，额外预留 4px 使卡片和 DDL 虚线保持视觉透气
    const touchesDdlEdge = ddlSet.has(Math.round(ev.startMin)) || ddlSet.has(Math.round(ev.endMin))
    const requiredH = touchesDdlEdge ? minEventPx + 4 : minEventPx

    if (currentH < requiredH && currentH > 0) {
      const factor = requiredH / currentH
      for (const seg of covered) {
        seg.height *= factor
      }
    }
  }

  // 累积生成严格单调递增坐标段
  const segments: ElasticSegment[] = []
  let cursorY = 0
  for (const seg of rawSegments) {
    const nextY = cursorY + seg.height
    segments.push({
      startMin: seg.startMin,
      endMin: seg.endMin,
      startY: cursorY,
      endY: nextY,
      kind: seg.kind,
    })
    cursorY = nextY
  }

  return createScaleFromSegments(safeStart, safeEnd, segments)
}

/**
 * 周视图小时级弹性时间轴：
 * - 全周 7 天均无日程且无 DDL 的空小时适度压缩（38px），保持首屏紧凑；
 * - 某小时存在密集短日程或临近 DDL 时自动增高（最高 112px），避免短卡片硬顶覆盖后续日程或 DDL。
 */
export function buildWeekElasticScale(
  eventsByDay: ElasticIntervalInput[][],
  ddlsByDay: ElasticDdlInput[][],
  startMin: number,
  endMin: number,
  options: WeekElasticOptions = {},
): ElasticTimeScale {
  const startHour = Math.floor(startMin / 60)
  const endHour = Math.ceil(endMin / 60)
  if (endHour <= startHour) {
    return createScaleFromSegments(startMin, startMin, [])
  }

  const emptyHourPx = options.emptyHourPx ?? 38
  const normalHourPx = options.normalHourPx ?? 52
  const maxDenseHourPx = options.maxDenseHourPx ?? 112
  const minCardPx = options.minCardPx ?? 24

  const dayCount = Math.max(eventsByDay.length, ddlsByDay.length)
  const segments: ElasticSegment[] = []
  let cursorY = 0

  for (let h = startHour; h < endHour; h++) {
    const hStart = h * 60
    const hEnd = (h + 1) * 60
    let hasAnyActivity = false
    let requiredH = normalHourPx

    for (let d = 0; d < dayCount; d++) {
      const dayEvents = (eventsByDay[d] ?? [])
        .filter((ev) => ev.endMin > hStart && ev.startMin < hEnd)
        .sort((a, b) => a.startMin - b.startMin)
      const dayDdls = (ddlsByDay[d] ?? [])
        .filter((m) => m.minutes >= hStart && m.minutes <= hEnd)
        .sort((a, b) => a.minutes - b.minutes)

      // 下一小时紧邻开头的日程，用于判断是否会被当前小时末尾的短卡片顶到
      const nextHourHeadEvents = (eventsByDay[d] ?? []).filter(
        (ev) => ev.startMin >= hEnd && ev.startMin <= hEnd + 15,
      )

      if (dayEvents.length === 0 && dayDdls.length === 0) continue
      hasAnyActivity = true

      // 同小时内多个不重叠日程/DDL，按条目数保底高度
      const itemCount = dayEvents.length + dayDdls.filter((m) => m.minutes < hEnd).length
      if (itemCount >= 2) {
        requiredH = Math.max(requiredH, itemCount * (minCardPx + 8))
      }

      // 针对短日程或紧邻后续日程/DDL 的卡片，放大该小时高度让短卡片在自身时间段内不外溢
      for (let idx = 0; idx < dayEvents.length; idx++) {
        const ev = dayEvents[idx]
        const dur = ev.endMin - ev.startMin
        const inHourStart = Math.max(ev.startMin, hStart)

        // 找到该卡片之后最近的下一个非重叠日程起点或 DDL 时刻
        let nextBoundary = hEnd
        for (let j = idx + 1; j < dayEvents.length; j++) {
          if (dayEvents[j].startMin >= ev.endMin - 0.01) {
            nextBoundary = Math.min(nextBoundary, dayEvents[j].startMin)
            break
          }
        }
        for (const ddl of dayDdls) {
          if (ddl.minutes >= ev.endMin - 0.01 && ddl.minutes > inHourStart) {
            nextBoundary = Math.min(nextBoundary, ddl.minutes)
            break
          }
        }

        const hasImmediateFollower =
          nextBoundary < hEnd ||
          dayDdls.some((m) => m.minutes === hEnd) ||
          nextHourHeadEvents.length > 0

        if (dur < 30 && ev.startMin >= hStart) {
          const availMin = Math.max(12, nextBoundary - inHourStart)
          if (hasImmediateFollower || availMin < 30) {
            const needed = Math.ceil(((minCardPx + 3) / availMin) * 60)
            requiredH = Math.max(requiredH, needed)
          }
        }

        // 若日程结束后紧跟本小时内 DDL（间隔 <= 25 分钟），保证两者间留白 >= 14px
        const followingDdl = dayDdls.find((m) => m.minutes > ev.endMin && m.minutes <= hEnd)
        if (followingDdl && followingDdl.minutes - ev.endMin <= 25) {
          const gapMin = Math.max(8, followingDdl.minutes - ev.endMin)
          requiredH = Math.max(requiredH, Math.ceil((14 / gapMin) * 60))
        }
      }
    }

    const hourH = hasAnyActivity
      ? clampNumber(requiredH, normalHourPx, maxDenseHourPx)
      : emptyHourPx

    segments.push({
      startMin: hStart,
      endMin: hEnd,
      startY: cursorY,
      endY: cursorY + hourH,
      kind: hasAnyActivity ? 'busy' : 'idle',
    })
    cursorY += hourH
  }

  return createScaleFromSegments(startHour * 60, endHour * 60, segments)
}

function formatTickMinute(totalMin: number): string {
  const clamped = Math.max(0, Math.min(24 * 60, Math.round(totalMin)))
  const hh = Math.floor(clamped / 60)
  const mm = clamped % 60
  return `${pad2(hh)}:${pad2(mm)}`
}

/**
 * 计算左侧时间轴的常规整点刻度与（日视图）重点时间节点刻度：
 * - 日视图自动补充日程起止时刻与 DDL 时刻；
 * - 重点节点与整点重合或像素间距 < 14px 时隐藏被挤压的整点数字；
 * - 两个紧邻重点节点（如 19:55 与 20:00 间距 10px）做轻量 ±2px 排斥微调，确保均清晰可读。
 */
export function computeAxisTicks(
  scale: ElasticTimeScale,
  visibleHours: number[],
  keyPoints: AxisKeyPointInput[],
  nowMinutes: number | null,
): {
  hourTicks: AxisHourTick[]
  keyTicks: AxisKeyTick[]
} {
  const nowY =
    nowMinutes !== null && nowMinutes >= scale.startMin && nowMinutes <= scale.endMin
      ? scale.minuteToY(nowMinutes)
      : null

  // 1) 去重并按优先级合并重点节点（同分钟：ddl > event-start > event-end）
  const priorityMap: Record<AxisKeyPointInput['kind'], number> = {
    ddl: 3,
    'event-start': 2,
    'event-end': 1,
  }
  const byMinute = new Map<number, AxisKeyPointInput>()
  for (const kp of keyPoints) {
    const m = Math.round(kp.minutes)
    if (m < scale.startMin || m > scale.endMin) continue
    const prev = byMinute.get(m)
    if (!prev || priorityMap[kp.kind] > priorityMap[prev.kind]) {
      byMinute.set(m, { minutes: m, kind: kp.kind })
    }
  }

  const sortedPoints = Array.from(byMinute.values()).sort((a, b) => a.minutes - b.minutes)
  const rawKeyTicks: Array<AxisKeyTick & { priority: number }> = []

  for (const kp of sortedPoints) {
    const y = scale.minuteToY(kp.minutes)
    if (nowY !== null && Math.abs(y - nowY) < 14) continue

    const edge: AxisKeyTick['edge'] =
      y < 9 ? 'top' : y > scale.totalHeight - 9 ? 'bottom' : 'middle'

    const candidate = {
      key: `${kp.kind}-${kp.minutes}`,
      minutes: kp.minutes,
      y,
      labelY: y,
      label: formatTickMinute(kp.minutes),
      kind: (kp.kind === 'ddl' ? 'ddl' : 'event') as 'event' | 'ddl',
      edge,
      priority: priorityMap[kp.kind],
    }

    const prev = rawKeyTicks[rawKeyTicks.length - 1]
    if (prev && y - prev.y < 8) {
      // 距离小于 8px 时保留优先级更高者（DDL 优先）
      if (candidate.priority > prev.priority) {
        rawKeyTicks[rawKeyTicks.length - 1] = candidate
      }
    } else {
      rawKeyTicks.push(candidate)
    }
  }

  // 2) 对间距在 8px–14px 的相邻重点刻度做轻量对称排斥（如 19:55 与 20:00），避免数字互相触碰
  for (let i = 1; i < rawKeyTicks.length; i++) {
    const prev = rawKeyTicks[i - 1]
    const curr = rawKeyTicks[i]
    const gap = curr.labelY - prev.labelY
    if (gap < 14) {
      const push = (14 - gap) / 2
      prev.labelY = Math.max(6, prev.labelY - push)
      curr.labelY = Math.min(Math.max(6, scale.totalHeight - 6), curr.labelY + push)
    }
  }

  const keyTicks: AxisKeyTick[] = rawKeyTicks.map(({ priority: _p, ...rest }) => rest)

  // 3) 整点刻度：若与当前时间胶囊或任意重点节点间距 < 14px，则隐藏整点数字避免重叠
  const firstVisibleHour = visibleHours[0] ?? Math.floor(scale.startMin / 60)
  const hourTicks: AxisHourTick[] = visibleHours.map((hour) => {
    const y = scale.minuteToY(hour * 60)
    const nextY = scale.minuteToY((hour + 1) * 60)
    const hiddenByTop = hour === firstVisibleHour
    const hiddenByNow = nowY !== null && Math.abs(y - nowY) < 14
    const hiddenByKey = keyTicks.some((kt) => Math.abs(y - kt.labelY) < 14 || Math.abs(y - kt.y) < 14)
    return {
      hour,
      y,
      label: hiddenByTop ? '' : `${pad2(hour)}:00`,
      hidden: hiddenByTop || hiddenByNow || hiddenByKey,
      hourHeightPx: Math.max(0, nextY - y),
    }
  })

  return { hourTicks, keyTicks }
}
