import type { AutoScheduleMode, InboxItem, TaskStatus } from '@/types/api'

/** 业务分类（保留现有 5 类，不裸露英文枚举） */
export const TASK_TYPE_LABELS: Record<string, string> = {
  PICKUP: '取件',
  PAYMENT: '缴费',
  BOOKING: '预约',
  RETURN: '归还',
  APPOINTMENT: '约定',
}

export const TASK_TYPE_OPTIONS = Object.entries(TASK_TYPE_LABELS).map(([code, label]) => ({
  code,
  label,
}))

export const TASK_STATUS_LABELS: Record<TaskStatus, string> = {
  CANDIDATE: '候选',
  PENDING_CONFIRM: '待确认',
  CONFIRMED: '已确认',
  SCHEDULED: '已排程',
  DONE: '已完成',
  CANCELLED: '已取消',
  EXPIRED: '已过期',
}

export const SOURCE_CHANNEL_META: Record<string, { label: string; badge: string }> = {
  QQ: { label: 'QQ', badge: 'QQ' },
  QQ_OFFICIAL: { label: 'QQ 官方', badge: 'QQ' },
  WECHAT: { label: '微信', badge: '微' },
  MANUAL: { label: '手动采集', badge: '手' },
  NOTIFY: { label: '系统通知', badge: '通' },
}

export type ReasonTone = 'warn' | 'danger' | 'neutral'

export interface ReasonMeta {
  code: string
  label: string
  tone: ReasonTone
}

export const REASON_META: Record<string, ReasonMeta> = {
  TIME_DEFAULTED: {
    code: 'TIME_DEFAULTED',
    label: '仅识别到日期，请核对具体时刻',
    tone: 'warn',
  },
  TIME_MISSING: {
    code: 'TIME_MISSING',
    label: '缺少具体时间',
    tone: 'warn',
  },
  TIME_VAGUE: {
    code: 'TIME_VAGUE',
    label: '时间表述模糊',
    tone: 'warn',
  },
  LOW_CONFIDENCE: {
    code: 'LOW_CONFIDENCE',
    label: '信息把握偏低，建议核对',
    tone: 'neutral',
  },
  TITLE_UNRECOGNIZED: {
    code: 'TITLE_UNRECOGNIZED',
    label: '主题待人工确认',
    tone: 'warn',
  },
  PLACE_AMBIGUOUS: {
    code: 'PLACE_AMBIGUOUS',
    label: '地点存在多个候选',
    tone: 'neutral',
  },
  CONFLICT: {
    code: 'CONFLICT',
    label: '与已有待办时间重叠',
    tone: 'danger',
  },
  MODE_MANUAL: {
    code: 'MODE_MANUAL',
    label: '保守模式拦截，等待确认',
    tone: 'neutral',
  },
  MERGED_ENRICHED: {
    code: 'MERGED_ENRICHED',
    label: '已从新消息补全信息，请核对',
    tone: 'neutral',
  },
}

/** 自动入程三档说明（收件箱浮层与权限控制页共用） */
export interface AutoScheduleModeMeta {
  code: AutoScheduleMode
  name: string
  recommended?: boolean
  shortLabel: string
  desc: string
  /** 对应档位的 AI 调用与 Token 消耗策略提示 */
  aiPolicyHint: string
}

export const AUTO_SCHEDULE_MODES: AutoScheduleModeMeta[] = [
  {
    code: 'CONSERVATIVE',
    name: '保守模式',
    shortLabel: '保守模式',
    desc: '所有识别到的待办均先进入收件箱，由人工确认后再写入日程。',
    aiPolicyHint: 'AI 策略：0 自动消耗，仅走本地规则；支持收件箱单条或批量手动触发 AI 优化。',
  },
  {
    code: 'BALANCED',
    name: '平衡模式',
    recommended: true,
    shortLabel: '平衡模式',
    desc: '高置信度 + 要素齐全 + 无时间冲突的事项自动入程；信息模糊、缺关键要素或存在时间冲突的事项拦入「待确认」；低置信度/闲聊类进入「候选」。',
    aiPolicyHint: 'AI 策略：正式待办与自动入程事项自动优化，候选/闲聊不消耗 Token。',
  },
  {
    code: 'AGGRESSIVE',
    name: '全自动模式',
    shortLabel: '全自动模式',
    desc: '中高置信度事项优先自动入程，仅在严重冲突或关键时间缺失时拦入「待确认」。',
    aiPolicyHint: 'AI 策略：全量托管，有效消息均由 AI 优化评估，中高置信自动入程。',
  },
]

export function getAutoScheduleMeta(mode: AutoScheduleMode | string | null | undefined): AutoScheduleModeMeta {
  const found = AUTO_SCHEDULE_MODES.find((m) => m.code === mode)
  return found ?? AUTO_SCHEDULE_MODES[1]
}

/** 业务分类中文标签，不暴露英文枚举 */
export function taskTypeLabel(item: Pick<InboxItem, 'type' | 'typeLabel'>): string {
  if (item.typeLabel && item.typeLabel.trim()) return item.typeLabel.trim()
  if (!item.type) return '约定'
  return TASK_TYPE_LABELS[item.type.toUpperCase()] ?? '约定'
}

/** 独立形态：日程（占用时间段） vs 截止任务（仅节点提醒） */
export type TaskFormKind = 'SCHEDULE' | 'DEADLINE' | 'UNSET'

export function detectTaskForm(item: Pick<InboxItem, 'windowStart' | 'windowEnd' | 'deadline'>): TaskFormKind {
  if (item.deadline && !item.windowStart && !item.windowEnd) {
    return 'DEADLINE'
  }
  if (item.windowStart || item.windowEnd) {
    return 'SCHEDULE'
  }
  if (item.deadline) {
    return 'DEADLINE'
  }
  return 'UNSET'
}

export function taskFormLabel(kind: TaskFormKind): string {
  if (kind === 'SCHEDULE') return '日程'
  if (kind === 'DEADLINE') return '截止任务'
  return '待补时间'
}

/** 读取或兜底推导拦截原因 */
export function resolveReasons(item: InboxItem): ReasonMeta[] {
  if (Array.isArray(item.reasons) && item.reasons.length > 0) {
    return item.reasons
      .map((code) => REASON_META[code])
      .filter((meta): meta is ReasonMeta => Boolean(meta))
  }

  const derived: ReasonMeta[] = []
  const hasAnyTime = Boolean(item.deadline || item.windowStart || item.windowEnd)
  const precision =
    item.timePrecision ??
    (typeof item.evidence?.timePrecision === 'string' ? item.evidence.timePrecision : null)
  const degraded = Boolean(item.degradedReason || item.evidence?.degraded)

  if (!hasAnyTime) {
    derived.push(REASON_META.TIME_MISSING)
  } else if (precision === 'RANGE') {
    derived.push(REASON_META.TIME_VAGUE)
  } else if (precision === 'DAY') {
    derived.push(REASON_META.TIME_DEFAULTED)
  }

  if (degraded || item.title === '待识别任务') {
    derived.push(REASON_META.TITLE_UNRECOGNIZED)
  }

  if (derived.length === 0) {
    derived.push(REASON_META.LOW_CONFIDENCE)
  }
  return derived
}

/** 置信度 Tooltip 文案（不直接裸露在卡片主视觉） */
export function confidenceTooltip(item: InboxItem): string {
  const pct = Math.round((item.confidence ?? 0) * 100)
  const explain = item.evidence?.confidenceExplain as
    | Record<string, { value?: number; weight?: number }>
    | undefined
  if (!explain || typeof explain !== 'object') {
    return `AI 综合置信度 ${pct}%`
  }
  const names: Record<string, string> = {
    c_time: '时间',
    c_place: '地点',
    c_type: '分类',
    c_title: '主题',
  }
  const parts = Object.entries(explain)
    .filter(([, node]) => node && typeof node.value === 'number')
    .map(([key, node]) => `${names[key] ?? key} ${Math.round((node.value ?? 0) * 100)}%`)
  return parts.length > 0 ? `AI 综合置信度 ${pct}%（${parts.join(' · ')}）` : `AI 综合置信度 ${pct}%`
}

/** 友好时间展示（今天/明天/MM-DD HH:mm） */
export function formatShortTime(value: string | null | undefined): string {
  if (!value) return ''
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return value
  const now = new Date()
  const dayStart = (d: Date) => new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime()
  const diffDays = Math.round((dayStart(date) - dayStart(now)) / 86_400_000)
  const hh = String(date.getHours()).padStart(2, '0')
  const mm = String(date.getMinutes()).padStart(2, '0')
  const timePart = `${hh}:${mm}`
  if (diffDays === 0) return `今天 ${timePart}`
  if (diffDays === 1) return `明天 ${timePart}`
  if (diffDays === -1) return `昨天 ${timePart}`
  const m = String(date.getMonth() + 1).padStart(2, '0')
  const d = String(date.getDate()).padStart(2, '0')
  return `${m}-${d} ${timePart}`
}

/** 卡片头部时间摘要 */
export function formatTimeSummary(item: Pick<InboxItem, 'windowStart' | 'windowEnd' | 'deadline'>): string {
  if (item.deadline && !item.windowStart && !item.windowEnd) {
    return `截止 ${formatShortTime(item.deadline)}`
  }
  if (item.windowStart && item.windowEnd) {
    const start = new Date(item.windowStart)
    const end = new Date(item.windowEnd)
    if (!Number.isNaN(start.getTime()) && !Number.isNaN(end.getTime())) {
      const sameDay =
        start.getFullYear() === end.getFullYear() &&
        start.getMonth() === end.getMonth() &&
        start.getDate() === end.getDate()
      if (sameDay) {
        const eh = String(end.getHours()).padStart(2, '0')
        const em = String(end.getMinutes()).padStart(2, '0')
        return `${formatShortTime(item.windowStart)}–${eh}:${em}`
      }
    }
    return `${formatShortTime(item.windowStart)} 至 ${formatShortTime(item.windowEnd)}`
  }
  if (item.windowStart) return `开始 ${formatShortTime(item.windowStart)}`
  if (item.windowEnd) return `结束 ${formatShortTime(item.windowEnd)}`
  if (item.deadline) return `截止 ${formatShortTime(item.deadline)}`
  return ''
}

/** 来源渠道一行汇总，如「QQ · 软工2班通知群 · 今天 14:20」 */
export function formatSourceLine(item: InboxItem): { badge: string; text: string } | null {
  const src = item.source
  const rawType =
    src?.sourceType ?? (typeof item.evidence?.sourceType === 'string' ? item.evidence.sourceType : null)
  const meta = rawType ? SOURCE_CHANNEL_META[rawType.toUpperCase()] : undefined
  const channel = src?.channelLabel || meta?.label || null
  const place = src?.conversation || src?.appName || null
  const sent = src?.sentAt ? formatShortTime(src.sentAt) : null
  const parts = [channel, place, sent].filter((v): v is string => Boolean(v && v.trim()))
  if (parts.length === 0) return null
  return {
    badge: meta?.badge ?? '源',
    text: parts.join(' · '),
  }
}

export interface HighlightSegment {
  text: string
  kind: 'plain' | 'time' | 'event' | 'place'
}

/** 利用 evidence 中的码位区间高亮原文中的时间/事件/地点词 */
export function highlightSourceText(
  sourceText: string | null | undefined,
  evidence: Record<string, unknown> | null | undefined,
): HighlightSegment[] {
  if (!sourceText) return []
  const chars = Array.from(sourceText)
  const n = chars.length
  const nested = (evidence?.evidence ?? evidence) as Record<string, unknown> | undefined
  if (!nested || typeof nested !== 'object') {
    return [{ text: sourceText, kind: 'plain' }]
  }

  const fieldKinds: Array<{ key: string; kind: HighlightSegment['kind'] }> = [
    { key: 'time', kind: 'time' },
    { key: 'place', kind: 'place' },
    { key: 'type', kind: 'event' },
    { key: 'title', kind: 'event' },
  ]

  const marks: Array<HighlightSegment['kind']> = new Array(n).fill('plain')
  for (const { key, kind } of fieldKinds) {
    const rawNode = nested[key] ?? evidence?.[key]
    const node = rawNode as { span?: unknown } | undefined
    if (!node || !Array.isArray(node.span) || node.span.length < 2) continue
    const start = Math.max(0, Math.min(n, Number(node.span[0])))
    const end = Math.max(start, Math.min(n, Number(node.span[1])))
    for (let i = start; i < end; i++) {
      // 时间和地点优先级高于通用事件词
      if (marks[i] === 'plain' || (marks[i] === 'event' && kind !== 'event')) {
        marks[i] = kind
      }
    }
  }

  const segments: HighlightSegment[] = []
  let i = 0
  while (i < n) {
    const kind = marks[i]
    let j = i + 1
    while (j < n && marks[j] === kind) j++
    segments.push({ text: chars.slice(i, j).join(''), kind })
    i = j
  }
  return segments
}
