export type ScheduleViewMode = 'day' | 'week' | 'month'

export const DAY_MINUTES = 24 * 60
export const SNAP_MINUTES = 15
export const MIN_RESIZE_MINUTES = 15
export const MIN_DAY_RESIZE_MINUTES = 5
export const MAX_PLAN_MINUTES = 4 * 60
/** 与后端 glean.plan.manual-start / manual-end 默认值对齐 */
export const MANUAL_START_MINUTES = 6 * 60
export const MANUAL_END_MINUTES = 23 * 60 + 30
/** 首屏聚焦与活跃底色时段 */
export const ACTIVE_START_HOUR = 8
export const ACTIVE_END_HOUR = 22

const WEEKDAYS_SHORT = ['周日', '周一', '周二', '周三', '周四', '周五', '周六']

export function pad2(n: number): string {
  return String(Math.floor(Math.abs(n))).padStart(2, '0')
}

export function startOfDay(date: Date): Date {
  return new Date(date.getFullYear(), date.getMonth(), date.getDate(), 0, 0, 0, 0)
}

export function addDays(date: Date, days: number): Date {
  const next = new Date(date.getFullYear(), date.getMonth(), date.getDate() + days, 0, 0, 0, 0)
  return next
}

export function addMonths(date: Date, months: number): Date {
  const targetMonth = new Date(date.getFullYear(), date.getMonth() + months, 1, 0, 0, 0, 0)
  const maxDay = new Date(targetMonth.getFullYear(), targetMonth.getMonth() + 1, 0).getDate()
  return new Date(
    targetMonth.getFullYear(),
    targetMonth.getMonth(),
    Math.min(date.getDate(), maxDay),
    0,
    0,
    0,
    0,
  )
}

/** 周一起始的周首日（00:00:00） */
export function startOfWeekMonday(date: Date): Date {
  const day = date.getDay()
  const offset = (day + 6) % 7
  return addDays(startOfDay(date), -offset)
}

export function startOfMonth(date: Date): Date {
  return new Date(date.getFullYear(), date.getMonth(), 1, 0, 0, 0, 0)
}

export function isSameDay(a: Date, b: Date): boolean {
  return (
    a.getFullYear() === b.getFullYear() &&
    a.getMonth() === b.getMonth() &&
    a.getDate() === b.getDate()
  )
}

export function isToday(date: Date): boolean {
  return isSameDay(date, new Date())
}

export function dayKey(date: Date): string {
  return `${date.getFullYear()}-${pad2(date.getMonth() + 1)}-${pad2(date.getDate())}`
}

export function weekdayShort(date: Date): string {
  return WEEKDAYS_SHORT[date.getDay()] ?? ''
}

export function formatMmDd(date: Date): string {
  return `${pad2(date.getMonth() + 1)}/${pad2(date.getDate())}`
}

export function formatHm(value: Date | string): string {
  const d = typeof value === 'string' ? new Date(value) : value
  if (Number.isNaN(d.getTime())) return typeof value === 'string' ? value : ''
  return `${pad2(d.getHours())}:${pad2(d.getMinutes())}`
}

export function formatMinutesHm(totalMinutes: number): string {
  const clamped = Math.max(0, Math.min(DAY_MINUTES, Math.round(totalMinutes)))
  const hh = Math.floor(clamped / 60)
  const mm = clamped % 60
  return `${pad2(hh)}:${pad2(mm)}`
}

export function formatTimeRange(start: Date | string, end: Date | string): string {
  return `${formatHm(start)}–${formatHm(end)}`
}

/** 本地时区带偏移量的 ISO-8601 字符串，与后端 OffsetDateTime 保持一致 */
export function toOffsetIso(date: Date): string {
  const offsetMin = -date.getTimezoneOffset()
  const sign = offsetMin >= 0 ? '+' : '-'
  const abs = Math.abs(offsetMin)
  const oh = pad2(Math.floor(abs / 60))
  const om = pad2(abs % 60)
  return (
    `${date.getFullYear()}-${pad2(date.getMonth() + 1)}-${pad2(date.getDate())}` +
    `T${pad2(date.getHours())}:${pad2(date.getMinutes())}:${pad2(date.getSeconds())}${sign}${oh}:${om}`
  )
}

export function dateAtMinutes(day: Date, minutes: number): Date {
  const d = startOfDay(day)
  d.setMinutes(Math.round(minutes))
  return d
}

export function minutesOfDay(date: Date): number {
  return date.getHours() * 60 + date.getMinutes() + date.getSeconds() / 60
}

export function snapMinutes(minutes: number, step = SNAP_MINUTES): number {
  return Math.round(minutes / step) * step
}

export function clampNumber(value: number, min: number, max: number): number {
  return Math.max(min, Math.min(max, value))
}

export interface ScheduleRange {
  from: Date
  to: Date
  days: Date[]
}

/** 计算当前视图的查询区间 [from, to) 及需要渲染的日期数组 */
export function getScheduleRange(mode: ScheduleViewMode, anchor: Date): ScheduleRange {
  const base = startOfDay(anchor)
  if (mode === 'day') {
    return {
      from: base,
      to: addDays(base, 1),
      days: [base],
    }
  }
  if (mode === 'week') {
    const mon = startOfWeekMonday(base)
    const days = Array.from({ length: 7 }, (_, i) => addDays(mon, i))
    return {
      from: mon,
      to: addDays(mon, 7),
      days,
    }
  }
  // 月视图：按周一至周日补齐整行（5 或 6 行）
  const first = startOfMonth(base)
  const gridStart = startOfWeekMonday(first)
  const lastOfMonth = new Date(base.getFullYear(), base.getMonth() + 1, 0, 0, 0, 0, 0)
  const lastWeekEnd = addDays(startOfWeekMonday(lastOfMonth), 7)
  const days: Date[] = []
  let cursor = gridStart
  while (cursor < lastWeekEnd) {
    days.push(cursor)
    cursor = addDays(cursor, 1)
  }
  return {
    from: gridStart,
    to: lastWeekEnd,
    days,
  }
}

export interface PeriodHeaderText {
  title: string
  rangeHint: string
}

/**
 * 顶栏区间标题：
 * - 周视图：「2026年12月 · 第2周」+「12/07 – 12/13」（以周四归属月份确定跨月周，配合起止日期无歧义）
 * - 日视图：「2026年12月11日」+「周五 · 今天」
 * - 月视图：「2026年12月」+「12/01 – 12/31」
 */
export function formatPeriodHeader(mode: ScheduleViewMode, anchor: Date): PeriodHeaderText {
  const base = startOfDay(anchor)
  if (mode === 'day') {
    const title = `${base.getFullYear()}年${base.getMonth() + 1}月${base.getDate()}日`
    const suffix = isToday(base) ? `${weekdayShort(base)} · 今天` : weekdayShort(base)
    return { title, rangeHint: suffix }
  }
  if (mode === 'week') {
    const mon = startOfWeekMonday(base)
    const sun = addDays(mon, 6)
    // 以本周周四决定主归属月份，避免跨月周标题跳跃
    const thu = addDays(mon, 3)
    const firstOfThuMonth = new Date(thu.getFullYear(), thu.getMonth(), 1)
    const firstWeekdayOffset = (firstOfThuMonth.getDay() + 6) % 7
    const weekOfMonth = Math.ceil((thu.getDate() + firstWeekdayOffset) / 7)
    const title = `${thu.getFullYear()}年${thu.getMonth() + 1}月 · 第${weekOfMonth}周`
    const crossYear = mon.getFullYear() !== sun.getFullYear()
    const rangeHint = crossYear
      ? `${mon.getFullYear()}/${formatMmDd(mon)} – ${sun.getFullYear()}/${formatMmDd(sun)}`
      : `${formatMmDd(mon)} – ${formatMmDd(sun)}`
    return { title, rangeHint }
  }
  const first = startOfMonth(base)
  const last = new Date(base.getFullYear(), base.getMonth() + 1, 0)
  return {
    title: `${base.getFullYear()}年${base.getMonth() + 1}月`,
    rangeHint: `${formatMmDd(first)} – ${formatMmDd(last)}`,
  }
}

/** 拖拽实时浮动标签，如「周六 14:15–14:45」 */
export function formatDragTargetLabel(start: Date, end: Date, showDate = false): string {
  const prefix = showDate ? `${formatMmDd(start)} ${weekdayShort(start)}` : weekdayShort(start)
  return `${prefix} ${formatHm(start)}–${formatHm(end)}`
}

/** 详情浮层日期时间摘要，如「12月12日 周六 · 14:15–14:45」 */
export function formatFullDateRange(startIso: string, endIso: string): string {
  const s = new Date(startIso)
  const e = new Date(endIso)
  if (Number.isNaN(s.getTime()) || Number.isNaN(e.getTime())) return `${startIso} – ${endIso}`
  const datePart = `${s.getMonth() + 1}月${s.getDate()}日 ${weekdayShort(s)}`
  if (isSameDay(s, e)) {
    return `${datePart} · ${formatHm(s)}–${formatHm(e)}`
  }
  return `${datePart} ${formatHm(s)} 至 ${e.getMonth() + 1}月${e.getDate()}日 ${formatHm(e)}`
}

/** 友好截止时间展示 */
export function formatDeadlineLabel(iso: string | null | undefined): string {
  if (!iso) return ''
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return iso
  const today = startOfDay(new Date())
  const target = startOfDay(d)
  const diffDays = Math.round((target.getTime() - today.getTime()) / 86_400_000)
  const time = formatHm(d)
  if (diffDays === 0) return `今天 ${time}`
  if (diffDays === 1) return `明天 ${time}`
  if (diffDays === -1) return `昨天 ${time}`
  return `${d.getMonth() + 1}月${d.getDate()}日 ${time}`
}

/** 计算时长中文文案，如「45 分钟」「1 小时 30 分」 */
export function formatDurationLabel(startIso: string, endIso: string): string {
  const s = new Date(startIso)
  const e = new Date(endIso)
  const mins = Math.max(1, Math.round((e.getTime() - s.getTime()) / 60_000))
  if (mins < 60) return `${mins} 分钟`
  const h = Math.floor(mins / 60)
  const m = mins % 60
  return m === 0 ? `${h} 小时` : `${h} 小时 ${m} 分`
}
