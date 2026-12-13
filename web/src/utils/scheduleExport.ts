import type { PlanItem } from '@/types/api'
import {
  ACTIVE_END_HOUR,
  ACTIVE_START_HOUR,
  dateAtMinutes,
  dayKey,
  DAY_MINUTES,
  formatHm,
  formatTimeRange,
  isToday,
  minutesOfDay,
  pad2,
  weekdayShort,
  type PeriodHeaderText,
  type ScheduleViewMode,
} from './scheduleDates'
import {
  extractScheduleKeyFields,
  getAiPlanReason,
  getCategoryPalette,
  type AllDayEntry,
  type DeadlineMarker,
} from './scheduleMeta'
import {
  buildElasticTimeScale,
  buildWeekElasticScale,
  computeAxisTicks,
  type AxisKeyPointInput,
} from './scheduleElasticScale'

export interface ScheduleExportPayload {
  viewMode: ScheduleViewMode
  period: PeriodHeaderText
  days: Date[]
  anchorMonth: number
  plans: PlanItem[]
  multiDayByDay: Record<string, AllDayEntry[]>
  deadlinesByDay: Record<string, DeadlineMarker[]>
}

const FONT_UI = '"PingFang SC", "Hiragino Sans GB", "Microsoft YaHei", "Inter", system-ui, sans-serif'
const FONT_MONO = 'ui-monospace, SFMono-Regular, Menlo, Consolas, monospace'

const COLOR = {
  canvas: '#f4f6f8',
  paper: '#ffffff',
  surface: '#f8fafb',
  line: '#e6ecea',
  lineStrong: '#d5dfdc',
  ink: '#1e293b',
  inkSoft: '#475569',
  muted: '#64748b',
  subtle: '#94a3b8',
  pine: '#1b6b5a',
  pineSoft: '#edf6f3',
  pineBorder: '#cbe5dc',
  warn: '#b45309',
  warnSoft: '#fffbeb',
  warnBorder: '#f5e1b5',
}

function roundRectPath(
  ctx: CanvasRenderingContext2D,
  x: number,
  y: number,
  w: number,
  h: number,
  r: number,
) {
  const radius = Math.min(r, w / 2, h / 2)
  ctx.beginPath()
  ctx.moveTo(x + radius, y)
  ctx.arcTo(x + w, y, x + w, y + h, radius)
  ctx.arcTo(x + w, y + h, x, y + h, radius)
  ctx.arcTo(x, y + h, x, y, radius)
  ctx.arcTo(x, y, x + w, y, radius)
  ctx.closePath()
}

function drawTruncatedText(
  ctx: CanvasRenderingContext2D,
  text: string,
  x: number,
  y: number,
  maxWidth: number,
) {
  if (maxWidth <= 4 || !text) return
  if (ctx.measureText(text).width <= maxWidth) {
    ctx.fillText(text, x, y)
    return
  }
  const chars = Array.from(text)
  let out = ''
  const ellipsis = '…'
  const ellipsisW = ctx.measureText(ellipsis).width
  for (const ch of chars) {
    if (ctx.measureText(out + ch).width + ellipsisW > maxWidth) break
    out += ch
  }
  ctx.fillText(out + ellipsis, x, y)
}

function wrapLines(
  ctx: CanvasRenderingContext2D,
  text: string,
  maxWidth: number,
  maxLines: number,
): string[] {
  if (!text || maxWidth <= 8 || maxLines <= 0) return []
  const chars = Array.from(text)
  const lines: string[] = []
  let current = ''

  for (let i = 0; i < chars.length; i++) {
    const ch = chars[i]
    if (ch === '\n') {
      lines.push(current)
      current = ''
      if (lines.length === maxLines) break
      continue
    }
    const next = current + ch
    if (ctx.measureText(next).width > maxWidth && current.length > 0) {
      if (lines.length === maxLines - 1) {
        // 最后一行截断并加省略号
        const ellipsis = '…'
        let trimmed = current
        while (trimmed.length > 0 && ctx.measureText(trimmed + ellipsis).width > maxWidth) {
          trimmed = Array.from(trimmed).slice(0, -1).join('')
        }
        lines.push(trimmed + ellipsis)
        return lines
      }
      lines.push(current)
      current = ch
    } else {
      current = next
    }
  }
  if (current && lines.length < maxLines) {
    lines.push(current)
  }
  return lines
}

/**
 * 动态计算日/周导出视野小时范围：
 * 默认聚焦 08:00–22:00；若当期有更早或更晚的日程则自动外扩，避免大片深夜空白。
 */
function resolveExportHours(days: Date[], plans: PlanItem[]): { startHour: number; endHour: number } {
  let startHour = ACTIVE_START_HOUR
  let endHour = ACTIVE_END_HOUR
  if (days.length === 0) return { startHour, endHour }

  const rangeStart = dateAtMinutes(days[0], 0)
  const rangeEnd = dateAtMinutes(days[days.length - 1], DAY_MINUTES)

  for (const plan of plans) {
    const s = new Date(plan.start)
    const e = new Date(plan.end)
    if (Number.isNaN(s.getTime()) || Number.isNaN(e.getTime())) continue
    if (s >= rangeEnd || e <= rangeStart) continue

    const sMin = s < rangeStart ? 0 : minutesOfDay(s)
    const eMin = e > rangeEnd ? DAY_MINUTES : minutesOfDay(e)
    const sH = Math.floor(sMin / 60)
    const eH = Math.ceil(eMin / 60)
    if (sH < startHour) startHour = Math.max(0, sH)
    if (eH > endHour) endHour = Math.min(24, eH)
  }
  return { startHour, endHour }
}

interface ExportLayoutCard {
  plan: PlanItem
  startMin: number
  endMin: number
  lane: number
  laneCount: number
}

function layoutDayPlansTrueOverlap(day: Date, plans: PlanItem[]): ExportLayoutCard[] {
  const dayStart = dateAtMinutes(day, 0)
  const dayEnd = dateAtMinutes(day, DAY_MINUTES)
  const raw: Array<{ plan: PlanItem; startMin: number; endMin: number }> = []

  for (const plan of plans) {
    const s = new Date(plan.start)
    const e = new Date(plan.end)
    if (Number.isNaN(s.getTime()) || Number.isNaN(e.getTime())) continue
    if (s >= dayEnd || e <= dayStart) continue
    const startMin = s <= dayStart ? 0 : minutesOfDay(s)
    const endMin = e >= dayEnd ? DAY_MINUTES : Math.max(startMin + 1, minutesOfDay(e))
    raw.push({ plan, startMin, endMin })
  }

  raw.sort((a, b) => a.startMin - b.startMin || b.endMin - a.endMin)
  const out: ExportLayoutCard[] = []
  let cluster: typeof raw = []
  let clusterEnd = -1

  const flush = () => {
    if (cluster.length === 0) return
    const laneEnds: number[] = []
    const assigned: Array<{ item: (typeof raw)[number]; lane: number }> = []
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
      out.push({
        plan: item.plan,
        startMin: item.startMin,
        endMin: item.endMin,
        lane,
        laneCount,
      })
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
      flush()
      cluster.push(item)
      clusterEnd = item.endMin
    }
  }
  flush()
  return out
}

function formatExportTimestamp(): string {
  const now = new Date()
  return `${now.getFullYear()}-${pad2(now.getMonth() + 1)}-${pad2(now.getDate())} ${pad2(now.getHours())}:${pad2(now.getMinutes())}`
}

function drawHeader(
  ctx: CanvasRenderingContext2D,
  payload: ScheduleExportPayload,
  x: number,
  y: number,
  width: number,
) {
  const modeLabel =
    payload.viewMode === 'week' ? '周计划' : payload.viewMode === 'day' ? '日计划' : '月历'

  // 模式胶囊
  ctx.font = `600 13px ${FONT_UI}`
  const badgeW = ctx.measureText(modeLabel).width + 22
  roundRectPath(ctx, x, y + 4, badgeW, 26, 13)
  ctx.fillStyle = COLOR.pineSoft
  ctx.fill()
  ctx.strokeStyle = COLOR.pineBorder
  ctx.lineWidth = 1
  ctx.stroke()
  ctx.fillStyle = COLOR.pine
  ctx.textBaseline = 'middle'
  ctx.fillText(modeLabel, x + 11, y + 17)

  // 主标题
  ctx.font = `700 24px ${FONT_UI}`
  ctx.fillStyle = COLOR.ink
  const titleX = x + badgeW + 12
  ctx.fillText(payload.period.title, titleX, y + 18)

  // 日期起止副标
  const titleW = ctx.measureText(payload.period.title).width
  ctx.font = `500 13px ${FONT_MONO}`
  const rangeW = ctx.measureText(payload.period.rangeHint).width + 18
  const rangeX = titleX + titleW + 12
  roundRectPath(ctx, rangeX, y + 5, rangeW, 24, 12)
  ctx.fillStyle = COLOR.surface
  ctx.fill()
  ctx.strokeStyle = COLOR.line
  ctx.stroke()
  ctx.fillStyle = COLOR.muted
  ctx.fillText(payload.period.rangeHint, rangeX + 9, y + 17)

  // 右侧：分类色点图例 + 日程与截止总数
  const ddlTotal = Object.values(payload.deadlinesByDay).reduce((sum, list) => sum + list.length, 0)
  const countText =
    ddlTotal > 0 ? `共 ${payload.plans.length} 项安排 · ${ddlTotal} 项截止` : `共 ${payload.plans.length} 项安排`
  ctx.font = `500 13px ${FONT_UI}`
  const countW = ctx.measureText(countText).width
  ctx.fillStyle = COLOR.muted
  ctx.fillText(countText, x + width - countW, y + 17)

  const legendTypes = ['PICKUP', 'PAYMENT', 'BOOKING', 'RETURN', 'APPOINTMENT']
  let cursorRight = x + width - countW - 20
  ctx.font = `500 12px ${FONT_UI}`
  for (let i = legendTypes.length - 1; i >= 0; i--) {
    const p = getCategoryPalette(legendTypes[i])
    const labelW = ctx.measureText(p.label).width
    const itemW = labelW + 14
    if (cursorRight - itemW < rangeX + rangeW + 20) break
    cursorRight -= itemW
    ctx.beginPath()
    ctx.arc(cursorRight + 4, y + 17, 4, 0, Math.PI * 2)
    ctx.fillStyle = p.bar
    ctx.fill()
    ctx.fillStyle = COLOR.inkSoft
    ctx.fillText(p.label, cursorRight + 12, y + 17)
    cursorRight -= 10
  }
}

function drawFooter(
  ctx: CanvasRenderingContext2D,
  x: number,
  y: number,
  width: number,
) {
  ctx.beginPath()
  ctx.moveTo(x, y)
  ctx.lineTo(x + width, y)
  ctx.strokeStyle = COLOR.line
  ctx.lineWidth = 1
  ctx.stroke()

  // 左侧柔和品牌标识
  ctx.beginPath()
  ctx.arc(x + 6, y + 22, 4.5, 0, Math.PI * 2)
  ctx.fillStyle = COLOR.pine
  ctx.fill()

  ctx.font = `600 12.5px ${FONT_UI}`
  ctx.fillStyle = COLOR.pine
  ctx.textBaseline = 'middle'
  ctx.fillText('拾零 Glean', x + 17, y + 22)

  ctx.font = `400 12px ${FONT_UI}`
  ctx.fillStyle = COLOR.subtle
  ctx.fillText('· 让零碎日常各归其位', x + 90, y + 22)

  // 右侧导出时间
  const rightText = `导出于 ${formatExportTimestamp()}`
  ctx.font = `400 11.5px ${FONT_MONO}`
  const rw = ctx.measureText(rightText).width
  ctx.fillStyle = COLOR.subtle
  ctx.fillText(rightText, x + width - rw, y + 22)
}

function renderTimeGridCanvas(
  payload: ScheduleExportPayload,
  options: { scale: number; outerPad: number },
): HTMLCanvasElement {
  const isDay = payload.viewMode === 'day'
  const { startHour, endHour } = resolveExportHours(payload.days, payload.plans)
  const hourCount = Math.max(1, endHour - startHour)
  const visibleHours = Array.from({ length: hourCount }, (_, i) => startHour + i)

  const outerPad = options.outerPad
  const innerPadX = 28
  const innerPadTop = 24
  const headerH = 44
  const colHeadH = 42
  const gutterW = 64
  const footerH = 40
  const footerGap = 16

  const minOffset = startHour * 60
  const maxOffset = endHour * 60

  // 预计算每日排程布局与弹性时间轴（确保导出日/周图同样零压盖、紧凑清晰）
  const cardsByDay = payload.days.map((day) => layoutDayPlansTrueOverlap(day, payload.plans))
  const visibleDdlsByDay = payload.days.map((day) =>
    (payload.deadlinesByDay[dayKey(day)] ?? [])
      .filter((m) => m.minutes >= minOffset && m.minutes <= maxOffset)
      .sort((a, b) => a.minutes - b.minutes),
  )

  const elasticScale = isDay
    ? buildElasticTimeScale(
        (cardsByDay[0] ?? [])
          .filter((c) => c.endMin > minOffset && c.startMin < maxOffset)
          .map((c) => ({ startMin: Math.round(c.startMin), endMin: Math.round(c.endMin) })),
        (visibleDdlsByDay[0] ?? []).map((m) => ({ minutes: m.minutes })),
        minOffset,
        maxOffset,
      )
    : buildWeekElasticScale(
        cardsByDay.map((list) =>
          list
            .filter((c) => c.endMin > minOffset && c.startMin < maxOffset)
            .map((c) => ({ startMin: Math.round(c.startMin), endMin: Math.round(c.endMin) })),
        ),
        visibleDdlsByDay.map((list) => list.map((m) => ({ minutes: m.minutes }))),
        minOffset,
        maxOffset,
      )

  const exportKeyPoints: AxisKeyPointInput[] = []
  if (isDay) {
    for (const c of cardsByDay[0] ?? []) {
      if (c.endMin <= minOffset || c.startMin >= maxOffset) continue
      if (c.startMin >= minOffset && c.startMin <= maxOffset) {
        exportKeyPoints.push({ minutes: Math.round(c.startMin), kind: 'event-start' })
      }
      if (c.endMin >= minOffset && c.endMin <= maxOffset) {
        exportKeyPoints.push({ minutes: Math.round(c.endMin), kind: 'event-end' })
      }
    }
    for (const m of visibleDdlsByDay[0] ?? []) {
      exportKeyPoints.push({ minutes: m.minutes, kind: 'ddl' })
    }
  }
  const axisTicks = computeAxisTicks(elasticScale, visibleHours, exportKeyPoints, null)

  // 顶部「全天/截止」紧凑栏：跨天项 + 当日 DDL 汇总胶囊
  const hasTopBar = payload.days.some((d) => {
    const k = dayKey(d)
    return (
      (payload.multiDayByDay[k]?.length ?? 0) > 0 || (payload.deadlinesByDay[k]?.length ?? 0) > 0
    )
  })
  const maxTopRows = hasTopBar
    ? Math.min(
        3,
        Math.max(
          ...payload.days.map((d) => {
            const k = dayKey(d)
            const ddlRow = (payload.deadlinesByDay[k]?.length ?? 0) > 0 ? 1 : 0
            return ddlRow + (payload.multiDayByDay[k]?.length ?? 0)
          }),
        ),
      )
    : 0
  const allDayH = hasTopBar ? maxTopRows * 24 + 12 : 0

  // 落在导出视窗之外的非活跃时段 DDL（如 23:59 当日截止）汇总在底部轻条，避免强撑深夜空白又不遗漏
  const offWindowDdlsByDay = payload.days.map((d) =>
    (payload.deadlinesByDay[dayKey(d)] ?? []).filter(
      (m) => m.minutes < minOffset || m.minutes > maxOffset,
    ),
  )
  const maxOffWindowRows = Math.min(
    2,
    Math.max(0, ...offWindowDdlsByDay.map((list) => list.length)),
  )
  const offWindowH = maxOffWindowRows > 0 ? maxOffWindowRows * 22 + 12 : 0

  const cardW = isDay ? 920 : 1320
  const gridW = cardW - innerPadX * 2
  const gridH = Math.max(160, Math.round(elasticScale.totalHeight))
  const cardH =
    innerPadTop +
    headerH +
    14 +
    colHeadH +
    allDayH +
    gridH +
    offWindowH +
    footerGap +
    footerH +
    16
  const totalW = cardW + outerPad * 2
  const totalH = cardH + outerPad * 2

  const canvas = document.createElement('canvas')
  canvas.width = Math.round(totalW * options.scale)
  canvas.height = Math.round(totalH * options.scale)
  const ctx = canvas.getContext('2d')!
  ctx.scale(options.scale, options.scale)

  // 背景
  ctx.fillStyle = outerPad > 0 ? COLOR.canvas : COLOR.paper
  ctx.fillRect(0, 0, totalW, totalH)

  // 卡片底板
  if (outerPad > 0) {
    ctx.save()
    ctx.shadowColor = 'rgba(15, 35, 30, 0.07)'
    ctx.shadowBlur = 20
    ctx.shadowOffsetY = 6
    roundRectPath(ctx, outerPad, outerPad, cardW, cardH, 18)
    ctx.fillStyle = COLOR.paper
    ctx.fill()
    ctx.restore()

    roundRectPath(ctx, outerPad, outerPad, cardW, cardH, 18)
    ctx.strokeStyle = COLOR.line
    ctx.lineWidth = 1
    ctx.stroke()
  }

  const contentX = outerPad + innerPadX
  const headerY = outerPad + innerPadTop
  drawHeader(ctx, payload, contentX, headerY, gridW)

  // 日历网格外框
  const boxY = headerY + headerH + 14
  const boxH = colHeadH + allDayH + gridH + offWindowH
  roundRectPath(ctx, contentX, boxY, gridW, boxH, 12)
  ctx.fillStyle = COLOR.paper
  ctx.fill()
  ctx.strokeStyle = COLOR.line
  ctx.lineWidth = 1
  ctx.stroke()

  ctx.save()
  roundRectPath(ctx, contentX, boxY, gridW, boxH, 12)
  ctx.clip()

  const colsX = contentX + gutterW
  const colsW = gridW - gutterW
  const colW = colsW / payload.days.length

  // 列头背景
  ctx.fillStyle = COLOR.surface
  ctx.fillRect(contentX, boxY, gridW, colHeadH)
  ctx.beginPath()
  ctx.moveTo(contentX, boxY + colHeadH)
  ctx.lineTo(contentX + gridW, boxY + colHeadH)
  ctx.strokeStyle = COLOR.line
  ctx.stroke()

  ctx.font = `500 11px ${FONT_MONO}`
  ctx.fillStyle = COLOR.subtle
  ctx.textBaseline = 'middle'
  ctx.fillText('GMT+8', contentX + 12, boxY + colHeadH / 2)

  // 各日期列头
  payload.days.forEach((day, idx) => {
    const cx = colsX + idx * colW
    ctx.beginPath()
    ctx.moveTo(cx, boxY)
    ctx.lineTo(cx, boxY + boxH)
    ctx.strokeStyle = COLOR.line
    ctx.lineWidth = 1
    ctx.stroke()

    const todayFlag = isToday(day)
    const labelWday = weekdayShort(day)
    const labelDate = `${day.getDate()}`
    const center = cx + colW / 2

    if (todayFlag) {
      ctx.font = `600 12.5px ${FONT_UI}`
      ctx.fillStyle = COLOR.pine
      ctx.fillText(labelWday, center - 24, boxY + colHeadH / 2)
      ctx.beginPath()
      ctx.arc(center + 15, boxY + colHeadH / 2, 12, 0, Math.PI * 2)
      ctx.fillStyle = COLOR.pine
      ctx.fill()
      ctx.font = `600 12.5px ${FONT_MONO}`
      ctx.fillStyle = '#ffffff'
      const dw = ctx.measureText(labelDate).width
      ctx.fillText(labelDate, center + 15 - dw / 2, boxY + colHeadH / 2 + 0.5)
    } else {
      ctx.font = `500 12.5px ${FONT_UI}`
      ctx.fillStyle = COLOR.inkSoft
      ctx.fillText(labelWday, center - 22, boxY + colHeadH / 2)
      ctx.font = `600 13px ${FONT_MONO}`
      ctx.fillStyle = COLOR.ink
      ctx.fillText(labelDate, center + 9, boxY + colHeadH / 2 + 0.5)
    }
  })

  // 全天 / 截止精简栏（紧凑 ⚑ N 项截止计数胶囊 + 跨天事项）
  const gridY = boxY + colHeadH + allDayH
  if (hasTopBar) {
    const adY = boxY + colHeadH
    ctx.fillStyle = '#fafcfb'
    ctx.fillRect(contentX, adY, gridW, allDayH)
    ctx.beginPath()
    ctx.moveTo(contentX, gridY)
    ctx.lineTo(contentX + gridW, gridY)
    ctx.strokeStyle = COLOR.line
    ctx.stroke()

    ctx.font = `500 10.5px ${FONT_UI}`
    ctx.fillStyle = COLOR.muted
    const gLabel = '全天/截止'
    const gw = ctx.measureText(gLabel).width
    ctx.fillText(gLabel, contentX + (gutterW - gw) / 2, adY + allDayH / 2)

    payload.days.forEach((day, idx) => {
      const k = dayKey(day)
      const dayDdls = payload.deadlinesByDay[k] ?? []
      const multiEntries = payload.multiDayByDay[k] ?? []
      const cx = colsX + idx * colW
      let rowCursor = 0

      if (dayDdls.length > 0) {
        const py = adY + 6
        const pillText = `⚑ ${dayDdls.length} 项截止`
        ctx.font = `600 11px ${FONT_UI}`
        const pillW = Math.min(colW - 10, ctx.measureText(pillText).width + 16)
        roundRectPath(ctx, cx + 5, py, pillW, 20, 10)
        ctx.fillStyle = COLOR.warnSoft
        ctx.fill()
        ctx.strokeStyle = '#f2d590'
        ctx.stroke()
        ctx.fillStyle = COLOR.warn
        drawTruncatedText(ctx, pillText, cx + 13, py + 10.5, pillW - 14)
        rowCursor++
      }

      for (const entry of multiEntries.slice(0, Math.max(0, maxTopRows - rowCursor))) {
        const py = adY + 6 + rowCursor * 24
        const chipX = cx + 5
        const chipW = colW - 10
        roundRectPath(ctx, chipX, py, chipW, 20, 5)
        ctx.fillStyle = COLOR.pineSoft
        ctx.fill()
        ctx.strokeStyle = COLOR.pineBorder
        ctx.stroke()
        ctx.fillStyle = COLOR.pine
        ctx.fillRect(chipX, py + 1, 3, 18)
        ctx.font = `600 11px ${FONT_UI}`
        ctx.fillStyle = COLOR.pine
        drawTruncatedText(ctx, `跨天 ${entry.title}`, chipX + 8, py + 10.5, chipW - 13)
        rowCursor++
      }
    })
  }

  // 左侧刻度底色与今日列淡底
  ctx.fillStyle = '#fcfdfd'
  ctx.fillRect(contentX, gridY, gutterW, gridH)
  payload.days.forEach((day, idx) => {
    const cx = colsX + idx * colW
    if (!isDay && isToday(day)) {
      ctx.fillStyle = '#f6fbf9'
      ctx.fillRect(cx + 1, gridY, colW - 1, gridH)
    } else if (!isDay && (day.getDay() === 0 || day.getDay() === 6)) {
      ctx.fillStyle = 'rgba(248, 250, 251, 0.55)'
      ctx.fillRect(cx + 1, gridY, colW - 1, gridH)
    }
  })

  // 整点与半点参考线 + 左侧整点/重点节点刻度
  for (const tick of axisTicks.hourTicks) {
    const ly = gridY + tick.y
    if (tick.hour > startHour) {
      ctx.beginPath()
      ctx.moveTo(colsX, ly)
      ctx.lineTo(contentX + gridW, ly)
      ctx.strokeStyle = '#edf2f0'
      ctx.lineWidth = 1
      ctx.stroke()

      if (!tick.hidden && tick.label) {
        ctx.font = `500 11px ${FONT_MONO}`
        ctx.fillStyle = COLOR.subtle
        const tw = ctx.measureText(tick.label).width
        ctx.fillText(tick.label, contentX + gutterW - tw - 10, ly)
      }
    }
    if (tick.hourHeightPx >= 44) {
      const halfY = gridY + elasticScale.minuteToY(tick.hour * 60 + 30)
      ctx.save()
      ctx.setLineDash([3, 3])
      ctx.beginPath()
      ctx.moveTo(colsX, halfY)
      ctx.lineTo(contentX + gridW, halfY)
      ctx.strokeStyle = 'rgba(226, 234, 232, 0.7)'
      ctx.stroke()
      ctx.restore()
    }
  }

  // 日视图重点时间节点微标
  for (const kt of axisTicks.keyTicks) {
    const ty = gridY + kt.labelY
    ctx.font = `600 10.5px ${FONT_MONO}`
    const tw = ctx.measureText(kt.label).width
    const pillW = tw + 10
    const pillH = 15
    const pillX = contentX + gutterW - pillW - 5
    const pillY =
      kt.edge === 'top' ? ty + 1 : kt.edge === 'bottom' ? ty - pillH - 1 : ty - pillH / 2
    roundRectPath(ctx, pillX, pillY, pillW, pillH, 4)
    ctx.fillStyle = kt.kind === 'ddl' ? '#fffbeb' : '#eef5f3'
    ctx.fill()
    if (kt.kind === 'ddl') {
      ctx.strokeStyle = '#f2d590'
      ctx.lineWidth = 1
      ctx.stroke()
    }
    ctx.fillStyle = kt.kind === 'ddl' ? COLOR.warn : '#164e43'
    ctx.textBaseline = 'middle'
    ctx.fillText(kt.label, pillX + 5, pillY + pillH / 2 + 0.5)
  }

  // 竖直列分隔线
  payload.days.forEach((_, idx) => {
    const cx = colsX + idx * colW
    ctx.beginPath()
    ctx.moveTo(cx, gridY)
    ctx.lineTo(cx, gridY + gridH)
    ctx.strokeStyle = COLOR.line
    ctx.lineWidth = 1
    ctx.stroke()
  })

  // 绘制日程卡片（按弹性坐标严格落入真实起止分钟区间）
  payload.days.forEach((day, dayIdx) => {
    const cards = cardsByDay[dayIdx] ?? []
    const cx = colsX + dayIdx * colW
    const dayDdlMins = new Set((visibleDdlsByDay[dayIdx] ?? []).map((m) => Math.round(m.minutes)))

    for (const card of cards) {
      const clampedStart = Math.max(minOffset, card.startMin)
      const clampedEnd = Math.min(maxOffset, card.endMin)
      if (clampedEnd <= clampedStart) continue

      const laneW = (colW - 8) / card.laneCount
      const ex = cx + 4 + card.lane * laneW
      const ew = laneW - (card.laneCount > 1 ? 3 : 0)
      const ey = gridY + elasticScale.minuteToY(clampedStart)
      const naturalH = Math.max(0, elasticScale.minuteToY(clampedEnd) - elasticScale.minuteToY(clampedStart))
      const bottomInset = isDay ? (dayDdlMins.has(Math.round(clampedEnd)) ? 3 : 2) : 1
      let eh = Math.max(isDay ? 54 : 22, naturalH - bottomInset)
      if (ey + eh > gridY + gridH - 1) {
        eh = Math.max(20, gridY + gridH - 1 - ey)
      }

      const palette = getCategoryPalette(card.plan.taskType, card.plan.taskTypeLabel)
      const title = card.plan.title?.trim() || '未命名日程'
      const timeRange = formatTimeRange(card.plan.start, card.plan.end)

      // 卡片主体
      roundRectPath(ctx, ex, ey, ew, eh, isDay ? 9 : 7)
      ctx.fillStyle = palette.bg
      ctx.fill()
      ctx.strokeStyle = palette.border
      ctx.lineWidth = 1
      ctx.stroke()

      // 左侧分类色条
      ctx.save()
      roundRectPath(ctx, ex, ey, ew, eh, isDay ? 9 : 7)
      ctx.clip()
      ctx.fillStyle = palette.bar
      ctx.fillRect(ex, ey, isDay ? 4 : 3.5, eh)
      ctx.restore()

      // 文案排版
      const textX = ex + (isDay ? 12 : 9)
      const textMaxW = ew - (isDay ? 20 : 14)
      ctx.textBaseline = 'middle'

      if (isDay) {
        // 日视图双行富信息排版：第一行 分类胶囊 + 标题 + 右侧时间；第二行 关键信息徽章或排程说明
        const row1Y = ey + 17
        ctx.font = `600 11px ${FONT_UI}`
        const catW = ctx.measureText(palette.label).width + 14
        roundRectPath(ctx, textX, row1Y - 9, catW, 18, 9)
        ctx.fillStyle = palette.pillBg
        ctx.fill()
        ctx.strokeStyle = palette.border
        ctx.stroke()
        ctx.fillStyle = palette.text
        ctx.fillText(palette.label, textX + 7, row1Y + 0.5)

        ctx.font = `500 12px ${FONT_MONO}`
        const tw = ctx.measureText(timeRange).width
        ctx.fillStyle = palette.text
        ctx.fillText(timeRange, ex + ew - tw - 10, row1Y + 0.5)

        ctx.font = `600 13.5px ${FONT_UI}`
        ctx.fillStyle = COLOR.ink
        drawTruncatedText(ctx, title, textX + catW + 8, row1Y + 0.5, textMaxW - catW - tw - 22)

        // 第二行
        const row2Y = ey + 39
        const keyFields = extractScheduleKeyFields(card.plan.sourceSnippet, card.plan.place).slice(0, 2)
        if (keyFields.length > 0) {
          let kx = textX
          for (const field of keyFields) {
            const txt = `${field.label} ${field.value}`
            ctx.font = `600 11px ${FONT_UI}`
            const pillW = Math.min(240, ctx.measureText(txt).width + 14)
            if (kx + pillW > ex + ew - 10) break
            roundRectPath(ctx, kx, row2Y - 9, pillW, 18, 5)
            ctx.fillStyle = '#ffffff'
            ctx.fill()
            ctx.strokeStyle = palette.border
            ctx.stroke()
            ctx.fillStyle = field.kind === 'code' ? palette.text : COLOR.inkSoft
            drawTruncatedText(ctx, txt, kx + 7, row2Y + 0.5, pillW - 14)
            kx += pillW + 6
          }
        } else {
          const aiReason = getAiPlanReason(card.plan)
          if (aiReason) {
            ctx.font = `400 11.5px ${FONT_UI}`
            ctx.fillStyle = COLOR.muted
            drawTruncatedText(ctx, aiReason, textX, row2Y + 0.5, textMaxW)
          }
        }
      } else if (eh < 40) {
        // 周视图紧凑单行模式：把全部宽度留给标题
        ctx.font = `600 12px ${FONT_UI}`
        ctx.fillStyle = COLOR.ink
        drawTruncatedText(ctx, title, textX, ey + eh / 2, textMaxW)
      } else {
        ctx.font = `600 12.5px ${FONT_UI}`
        ctx.fillStyle = COLOR.ink
        const titleLines = wrapLines(ctx, title, textMaxW, eh >= 68 ? 2 : 1)
        let curY = ey + 13
        for (const line of titleLines) {
          ctx.fillText(line, textX, curY)
          curY += 16
        }
        ctx.font = `500 11px ${FONT_MONO}`
        ctx.fillStyle = palette.text
        drawTruncatedText(ctx, timeRange, textX, curY + 1, textMaxW)
      }
    }
  })

  // 绘制时间轴上的暖琥珀色 DDL 虚线与旗标胶囊（叠于日程块之上，不挤占日程宽度）
  payload.days.forEach((_day, dayIdx) => {
    const cx = colsX + dayIdx * colW
    const visibleDdls = visibleDdlsByDay[dayIdx] ?? []
    const dayCards = cardsByDay[dayIdx] ?? []

    // 10 分钟内多条 DDL 合并为单枚汇总旗标
    const groups: Array<{ minutes: number; timeLabel: string; markers: DeadlineMarker[] }> = []
    for (const m of visibleDdls) {
      const last = groups[groups.length - 1]
      if (last && Math.abs(m.minutes - last.minutes) <= 10) {
        last.markers.push(m)
      } else {
        groups.push({ minutes: m.minutes, timeLabel: m.timeLabel, markers: [m] })
      }
    }

    for (const grp of groups) {
      const ly = gridY + elasticScale.minuteToY(grp.minutes)
      // 贯穿该列的暖琥珀色细虚线
      ctx.save()
      ctx.setLineDash([4, 3])
      ctx.beginPath()
      ctx.moveTo(cx + 1, ly)
      ctx.lineTo(cx + colW - 1, ly)
      ctx.strokeStyle = '#d99b26'
      ctx.lineWidth = 1.4
      ctx.stroke()
      ctx.restore()

      // 紧凑圆角旗标胶囊（贴近顶/底边或紧邻卡片边缘自动防压盖偏移）
      const flagH = isDay ? 22 : 20
      let flagY = ly - flagH / 2
      if (ly > gridY + gridH - 16) {
        flagY = ly - flagH - 2
      } else if (ly < gridY + 14) {
        flagY = ly + 2
      } else {
        const endsAtDdl = dayCards.some((c) => Math.abs(c.endMin - grp.minutes) <= 1)
        const startsAtDdl = dayCards.some((c) => Math.abs(c.startMin - grp.minutes) <= 1)
        if (endsAtDdl && !startsAtDdl && ly < gridY + gridH - flagH - 4) {
          flagY = ly + 2
        } else if (startsAtDdl && !endsAtDdl && ly > gridY + flagH + 4) {
          flagY = ly - flagH - 2
        }
      }

      const flagText =
        grp.markers.length > 1
          ? `⚑ ${grp.timeLabel} · ${grp.markers.length} 项截止`
          : isDay
            ? `⚑ ${grp.timeLabel} 截止 · ${grp.markers[0].title}`
            : `⚑ ${grp.timeLabel} · ${grp.markers[0].title}`

      ctx.font = `600 ${isDay ? 11.5 : 10.5}px ${FONT_UI}`
      const maxFlagW = colW - 10
      const flagW = Math.min(maxFlagW, ctx.measureText(flagText).width + 14)
      const flagX = cx + 5

      roundRectPath(ctx, flagX, flagY, flagW, flagH, flagH / 2)
      ctx.fillStyle = '#fffbeb'
      ctx.fill()
      ctx.strokeStyle = '#f0cc7a'
      ctx.lineWidth = 1
      ctx.stroke()

      ctx.fillStyle = '#92400e'
      ctx.textBaseline = 'middle'
      drawTruncatedText(ctx, flagText, flagX + 7, flagY + flagH / 2 + 0.5, flagW - 14)
    }
  })

  // 底部非活跃时段截止汇总条（例如 23:59 截止）
  if (offWindowH > 0) {
    const owY = gridY + gridH
    ctx.fillStyle = '#fffdf5'
    ctx.fillRect(contentX, owY, gridW, offWindowH)
    ctx.beginPath()
    ctx.moveTo(contentX, owY)
    ctx.lineTo(contentX + gridW, owY)
    ctx.strokeStyle = '#f2d590'
    ctx.lineWidth = 1
    ctx.stroke()

    ctx.font = `600 10.5px ${FONT_UI}`
    ctx.fillStyle = COLOR.warn
    ctx.textBaseline = 'middle'
    const hasEarlyOff = offWindowDdlsByDay.some((list) => list.some((m) => m.minutes < minOffset))
    const hasLateOff = offWindowDdlsByDay.some((list) => list.some((m) => m.minutes > maxOffset))
    const owLabel = hasEarlyOff && hasLateOff ? '早晚截止' : hasEarlyOff ? '清晨截止' : '夜间截止'
    const owlW = ctx.measureText(owLabel).width
    ctx.fillText(owLabel, contentX + (gutterW - owlW) / 2, owY + offWindowH / 2)

    offWindowDdlsByDay.forEach((list, idx) => {
      const cx = colsX + idx * colW
      ctx.beginPath()
      ctx.moveTo(cx, owY)
      ctx.lineTo(cx, owY + offWindowH)
      ctx.strokeStyle = COLOR.line
      ctx.stroke()

      list.slice(0, maxOffWindowRows).forEach((m, rIdx) => {
        const py = owY + 6 + rIdx * 22
        const txt = `⚑ ${m.timeLabel} ${m.title}`
        ctx.font = `500 11px ${FONT_UI}`
        ctx.fillStyle = '#92400e'
        drawTruncatedText(ctx, txt, cx + 7, py + 9, colW - 14)
      })
    })
  }

  ctx.restore() // 结束外框裁剪

  drawFooter(ctx, contentX, boxY + boxH + footerGap, gridW)
  return canvas
}

function renderMonthCanvas(
  payload: ScheduleExportPayload,
  options: { scale: number; outerPad: number },
): HTMLCanvasElement {
  const outerPad = options.outerPad
  const innerPadX = 28
  const innerPadTop = 24
  const headerH = 44
  const weekHeadH = 36
  const rows = Math.ceil(payload.days.length / 7)
  const cellH = rows >= 6 ? 116 : 132
  const footerGap = 16
  const footerH = 40

  const cardW = 1320
  const gridW = cardW - innerPadX * 2
  const colW = gridW / 7
  const gridH = weekHeadH + rows * cellH
  const cardH = innerPadTop + headerH + 14 + gridH + footerGap + footerH + 16
  const totalW = cardW + outerPad * 2
  const totalH = cardH + outerPad * 2

  const canvas = document.createElement('canvas')
  canvas.width = Math.round(totalW * options.scale)
  canvas.height = Math.round(totalH * options.scale)
  const ctx = canvas.getContext('2d')!
  ctx.scale(options.scale, options.scale)

  ctx.fillStyle = outerPad > 0 ? COLOR.canvas : COLOR.paper
  ctx.fillRect(0, 0, totalW, totalH)

  if (outerPad > 0) {
    ctx.save()
    ctx.shadowColor = 'rgba(15, 35, 30, 0.07)'
    ctx.shadowBlur = 20
    ctx.shadowOffsetY = 6
    roundRectPath(ctx, outerPad, outerPad, cardW, cardH, 18)
    ctx.fillStyle = COLOR.paper
    ctx.fill()
    ctx.restore()
    roundRectPath(ctx, outerPad, outerPad, cardW, cardH, 18)
    ctx.strokeStyle = COLOR.line
    ctx.lineWidth = 1
    ctx.stroke()
  }

  const contentX = outerPad + innerPadX
  const headerY = outerPad + innerPadTop
  drawHeader(ctx, payload, contentX, headerY, gridW)

  const boxY = headerY + headerH + 14
  roundRectPath(ctx, contentX, boxY, gridW, gridH, 12)
  ctx.fillStyle = COLOR.paper
  ctx.fill()
  ctx.strokeStyle = COLOR.line
  ctx.stroke()

  ctx.save()
  roundRectPath(ctx, contentX, boxY, gridW, gridH, 12)
  ctx.clip()

  // 周几表头
  const weekLabels = ['周一', '周二', '周三', '周四', '周五', '周六', '周日']
  ctx.fillStyle = COLOR.surface
  ctx.fillRect(contentX, boxY, gridW, weekHeadH)
  ctx.textBaseline = 'middle'
  ctx.font = `600 12.5px ${FONT_UI}`
  weekLabels.forEach((label, idx) => {
    const cx = contentX + idx * colW
    ctx.fillStyle = idx >= 5 ? COLOR.muted : COLOR.inkSoft
    const lw = ctx.measureText(label).width
    ctx.fillText(label, cx + (colW - lw) / 2, boxY + weekHeadH / 2)
  })

  // 按日归组日程
  const plansByDay = new Map<string, PlanItem[]>()
  for (const plan of payload.plans) {
    const s = new Date(plan.start)
    if (Number.isNaN(s.getTime())) continue
    const k = dayKey(s)
    const list = plansByDay.get(k) ?? []
    list.push(plan)
    plansByDay.set(k, list)
  }
  for (const list of plansByDay.values()) {
    list.sort((a, b) => new Date(a.start).getTime() - new Date(b.start).getTime())
  }

  const maxPills = rows >= 6 ? 3 : 4

  payload.days.forEach((day, idx) => {
    const r = Math.floor(idx / 7)
    const c = idx % 7
    const cx = contentX + c * colW
    const cy = boxY + weekHeadH + r * cellH
    const otherMonth = day.getMonth() !== payload.anchorMonth
    const todayFlag = isToday(day)

    if (otherMonth) {
      ctx.fillStyle = '#f8fafb'
      ctx.fillRect(cx, cy, colW, cellH)
    } else if (c >= 5) {
      ctx.fillStyle = '#fbfcfc'
      ctx.fillRect(cx, cy, colW, cellH)
    }

    ctx.strokeStyle = COLOR.line
    ctx.lineWidth = 1
    ctx.strokeRect(cx, cy, colW, cellH)

    // 日期数字
    const numLabel = day.getDate() === 1 ? `${day.getMonth() + 1}月1日` : `${day.getDate()}`
    if (todayFlag) {
      ctx.beginPath()
      ctx.arc(cx + 20, cy + 18, 11, 0, Math.PI * 2)
      ctx.fillStyle = COLOR.pine
      ctx.fill()
      ctx.font = `600 12px ${FONT_MONO}`
      ctx.fillStyle = '#ffffff'
      const nw = ctx.measureText(numLabel).width
      ctx.fillText(numLabel, cx + 20 - nw / 2, cy + 18.5)
    } else {
      ctx.font = `600 12.5px ${FONT_UI}`
      ctx.fillStyle = otherMonth ? COLOR.subtle : COLOR.ink
      ctx.fillText(numLabel, cx + 10, cy + 18)
    }

    const dayPlans = plansByDay.get(dayKey(day)) ?? []
    const dayDdls = payload.deadlinesByDay[dayKey(day)] ?? []
    const combined: Array<
      | { kind: 'plan'; plan: PlanItem }
      | { kind: 'ddl'; marker: DeadlineMarker }
    > = [
      ...dayPlans.map((plan) => ({ kind: 'plan' as const, plan })),
      ...dayDdls.map((marker) => ({ kind: 'ddl' as const, marker })),
    ]
    const visible = combined.slice(0, maxPills)
    visible.forEach((entry, pIdx) => {
      const py = cy + 34 + pIdx * 22
      const px = cx + 7
      const pw = colW - 14

      if (entry.kind === 'plan') {
        const plan = entry.plan
        const palette = getCategoryPalette(plan.taskType, plan.taskTypeLabel)
        roundRectPath(ctx, px, py, pw, 18, 5)
        ctx.fillStyle = palette.pillBg
        ctx.fill()

        ctx.beginPath()
        ctx.arc(px + 8, py + 9, 2.8, 0, Math.PI * 2)
        ctx.fillStyle = palette.bar
        ctx.fill()

        const timeStr = formatHm(plan.start)
        ctx.font = `500 10.5px ${FONT_MONO}`
        ctx.fillStyle = palette.text
        ctx.fillText(timeStr, px + 14, py + 9.5)

        const timeW = ctx.measureText(timeStr).width
        ctx.font = `500 11px ${FONT_UI}`
        ctx.fillStyle = COLOR.ink
        drawTruncatedText(
          ctx,
          plan.title?.trim() || '未命名日程',
          px + 18 + timeW,
          py + 9.5,
          pw - 24 - timeW,
        )
      } else {
        const marker = entry.marker
        roundRectPath(ctx, px, py, pw, 18, 5)
        ctx.fillStyle = COLOR.warnSoft
        ctx.fill()

        const timeStr = `⚑ ${marker.timeLabel}`
        ctx.font = `600 10.5px ${FONT_MONO}`
        ctx.fillStyle = COLOR.warn
        ctx.fillText(timeStr, px + 6, py + 9.5)

        const timeW = ctx.measureText(timeStr).width
        ctx.font = `500 11px ${FONT_UI}`
        ctx.fillStyle = '#78350f'
        drawTruncatedText(ctx, marker.title, px + 10 + timeW, py + 9.5, pw - 16 - timeW)
      }
    })

    if (combined.length > maxPills) {
      ctx.font = `600 11px ${FONT_UI}`
      ctx.fillStyle = COLOR.pine
      ctx.fillText(`+${combined.length - maxPills} 项`, cx + 10, cy + cellH - 11)
    }
  })

  ctx.restore()
  drawFooter(ctx, contentX, boxY + gridH + footerGap, gridW)
  return canvas
}

function renderScheduleCanvas(
  payload: ScheduleExportPayload,
  options: { scale: number; outerPad: number },
): HTMLCanvasElement {
  if (payload.viewMode === 'month') {
    return renderMonthCanvas(payload, options)
  }
  return renderTimeGridCanvas(payload, options)
}

function buildFilename(payload: ScheduleExportPayload, ext: 'png' | 'pdf'): string {
  const safe = payload.period.title
    .replace(/\s*·\s*/g, '-')
    .replace(/[\\/:*?"<>|\s]+/g, '-')
    .replace(/-+/g, '-')
    .replace(/^-|-$/g, '')
  return `拾零日程-${safe}.${ext}`
}

function triggerBlobDownload(blob: Blob, filename: string) {
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url
  link.download = filename
  document.body.appendChild(link)
  link.click()
  document.body.removeChild(link)
  URL.revokeObjectURL(url)
}

/** 导出当前日程视图为 2x 高清浅色卡片 PNG 图片 */
export async function exportSchedulePng(payload: ScheduleExportPayload): Promise<void> {
  const canvas = renderScheduleCanvas(payload, { scale: 2, outerPad: 28 })
  const blob = await new Promise<Blob | null>((resolve) =>
    canvas.toBlob((b) => resolve(b), 'image/png', 1.0),
  )
  if (!blob) {
    throw new Error('生成图片失败，请重试')
  }
  triggerBlobDownload(blob, buildFilename(payload, 'png'))
}

/**
 * 导出当前日程视图为排版整洁的 A4 PDF 文档：
 * 按需动态导入 jspdf（首屏 0 体积增量），周/月视图自动采用横向 A4，日视图采用纵向 A4。
 */
export async function exportSchedulePdf(payload: ScheduleExportPayload): Promise<void> {
  const [{ jsPDF }, canvas] = await Promise.all([
    import('jspdf'),
    Promise.resolve(renderScheduleCanvas(payload, { scale: 2.2, outerPad: 0 })),
  ])

  const orientation = payload.viewMode === 'day' ? 'portrait' : 'landscape'
  const doc = new jsPDF({ orientation, unit: 'mm', format: 'a4', compress: true })

  const pageW = doc.internal.pageSize.getWidth()
  const pageH = doc.internal.pageSize.getHeight()
  const margin = 10
  const maxW = pageW - margin * 2
  const maxH = pageH - margin * 2

  const ratio = Math.min(maxW / canvas.width, maxH / canvas.height)
  const drawW = canvas.width * ratio
  const drawH = canvas.height * ratio
  const offsetX = (pageW - drawW) / 2
  const offsetY = Math.max(margin, (pageH - drawH) / 2)

  const dataUrl = canvas.toDataURL('image/png', 1.0)
  doc.addImage(dataUrl, 'PNG', offsetX, offsetY, drawW, drawH, undefined, 'FAST')
  doc.save(buildFilename(payload, 'pdf'))
}
