import type { TaskSourceDetail, TaskStatus } from '@/types/api'
import { formatShortTime, SOURCE_CHANNEL_META, TASK_TYPE_LABELS } from './inboxLabels'

export interface AllDayEntry {
  id: string
  taskId: string
  planId?: string | null
  title: string
  kind: 'deadline' | 'multiday'
  timeLabel: string
  taskType?: string | null
  taskTypeLabel?: string | null
}

/** 带具体时刻的截止红线标记（下沉到时间轴上以虚线 + 旗标胶囊呈现） */
export interface DeadlineMarker {
  id: string
  taskId: string
  planId?: string | null
  title: string
  deadlineIso: string
  dayKey: string
  /** 0..1439 当日分钟数（例如 15:00 → 900，23:59 → 1439） */
  minutes: number
  timeLabel: string
  taskType?: string | null
  taskTypeLabel?: string | null
  taskStatus?: TaskStatus | null
  taskVersion?: number | null
  place?: string | null
  sourceSnippet?: string | null
  reason?: string | null
}

/**
 * 日程分类低饱和莫兰迪色板（延续「拾零 Glean」晨曦浅色基调）。
 * 卡片采用左侧 3px 实色条 + 极浅透气底色，确保周视图高密度下依然清爽。
 */
export interface CategoryPalette {
  code: string
  label: string
  bar: string
  bg: string
  border: string
  hoverBorder: string
  text: string
  pillBg: string
}

const PALETTES: Record<string, CategoryPalette> = {
  PICKUP: {
    code: 'PICKUP',
    label: '取件',
    bar: '#1b6b5a',
    bg: '#f2f9f7',
    border: '#d5eae3',
    hoverBorder: '#9ccbc0',
    text: '#145346',
    pillBg: '#e7f4f0',
  },
  PAYMENT: {
    code: 'PAYMENT',
    label: '缴费',
    bar: '#c27803',
    bg: '#fefaf2',
    border: '#f3dfb6',
    hoverBorder: '#e2bd72',
    text: '#92400e',
    pillBg: '#fcf2dc',
  },
  BOOKING: {
    code: 'BOOKING',
    label: '预约',
    bar: '#3b6ea5',
    bg: '#f3f7fc',
    border: '#d2e2f3',
    hoverBorder: '#99bce2',
    text: '#244c77',
    pillBg: '#e8f1fb',
  },
  RETURN: {
    code: 'RETURN',
    label: '归还',
    bar: '#7c639c',
    bg: '#f8f5fc',
    border: '#e1d8ee',
    hoverBorder: '#bfa9dc',
    text: '#564172',
    pillBg: '#efe8f8',
  },
  APPOINTMENT: {
    code: 'APPOINTMENT',
    label: '约定',
    bar: '#2e7d6b',
    bg: '#f4f8f7',
    border: '#d5e6e2',
    hoverBorder: '#9bc4bb',
    text: '#1f594c',
    pillBg: '#e8f3f0',
  },
}

const DEFAULT_PALETTE = PALETTES.APPOINTMENT

export function getCategoryPalette(
  taskType?: string | null,
  taskTypeLabel?: string | null,
): CategoryPalette {
  if (taskType) {
    const key = taskType.trim().toUpperCase()
    if (PALETTES[key]) return PALETTES[key]
  }
  if (taskTypeLabel) {
    const matched = Object.values(PALETTES).find((p) => p.label === taskTypeLabel.trim())
    if (matched) return matched
  }
  return {
    ...DEFAULT_PALETTE,
    label: taskTypeLabel?.trim() || (taskType ? TASK_TYPE_LABELS[taskType.toUpperCase()] : '') || '日程',
  }
}

export interface ScheduleKeyField {
  kind: 'code' | 'meeting' | 'url' | 'place'
  label: string
  value: string
  href?: string
}

/**
 * 从原始采集文本与地点字段中提取关键信息（取件码/核销码、会议号、链接、地点），
 * 供日程详情浮层与提醒卡片高亮展示及一键复制。
 */
export function extractScheduleKeyFields(
  sourceText?: string | null,
  place?: string | null,
): ScheduleKeyField[] {
  const fields: ScheduleKeyField[] = []
  const seen = new Set<string>()

  const push = (field: ScheduleKeyField) => {
    const clean = field.value.trim()
    if (!clean) return
    const key = `${field.kind}:${clean.toLowerCase()}`
    if (seen.has(key)) return
    seen.add(key)
    fields.push({ ...field, value: clean })
  }

  const text = sourceText?.trim() ?? ''
  if (text) {
    // 1. 显式标注的取件码 / 提货码 / 核销码 / 取餐码 / 验证码
    const labelledCodeRegex =
      /(取件码|提货码|取货码|核销码|取餐码|开箱码|验证码)[：:\s为是]*([A-Za-z0-9][A-Za-z0-9-]{2,15})/g
    let match: RegExpExecArray | null
    while ((match = labelledCodeRegex.exec(text)) !== null) {
      push({ kind: 'code', label: match[1], value: match[2] })
    }

    // 2. 典型快递货架码（如 4-2-108、12-3-2045），避免把日期 2026-12-11 误识别为取件码
    const shelfRegex = /(?<![\d-])(\d{1,2}-\d{1,2}-\d{3,5})(?![\d-])/g
    while ((match = shelfRegex.exec(text)) !== null) {
      const candidate = match[1]
      if (!/^(19|20)\d{2}-/.test(candidate)) {
        push({ kind: 'code', label: '取件码', value: candidate })
      }
    }

    // 3. 线上会议号 / 房间号
    const meetingRegex =
      /(会议号|腾讯会议|飞书会议|钉钉会议|房间号)[：:\s为是]*([\d]{3}[\s-]?[\d]{3}[\s-]?[\d]{3,4})/g
    while ((match = meetingRegex.exec(text)) !== null) {
      push({ kind: 'meeting', label: match[1], value: match[2].replace(/\s+/g, ' ') })
    }

    // 4. URL 链接
    const urlRegex = /(https?:\/\/[^\s"'<>，。！？；、）】」\u4e00-\u9fa5]+)/g
    while ((match = urlRegex.exec(text)) !== null) {
      const rawUrl = match[1].replace(/[.,;:!?)]+$/, '')
      push({ kind: 'url', label: '链接', value: rawUrl, href: rawUrl })
    }
  }

  // 5. 地点信息
  if (place && place.trim()) {
    push({ kind: 'place', label: '地点', value: place.trim() })
  }

  return fields
}

/** 来源渠道友好一行文案（绝不裸露 MANUAL / QQ_OFFICIAL 等英文代码） */
export function formatTaskSourceLine(source?: TaskSourceDetail | null): { badge: string; text: string } | null {
  if (!source) return null
  const rawType = source.sourceType?.toUpperCase()
  const meta = rawType ? SOURCE_CHANNEL_META[rawType] : undefined
  const channel = source.channelLabel?.trim() || meta?.label || '消息来源'
  const conv = source.conversationName?.trim() || source.appName?.trim() || null
  const sender = source.sender?.trim() || null
  const sentAt = source.capturedAt ? formatShortTime(source.capturedAt) : null
  const parts = [channel, conv, sender, sentAt].filter((v): v is string => Boolean(v))
  if (parts.length === 0) return null
  return {
    badge: meta?.badge ?? '源',
    text: parts.join(' · '),
  }
}

/**
 * 仅当排程来源为真实 AI 排程（scheduleSource === 'AI'）且个性化理由非空时返回说明文案；
 * 规则排程（RULE）与手动改期（MANUAL）一律返回空字符串，彻底移除假 AI 模板文案。
 */
export function getAiPlanReason(
  plan?: { scheduleSource?: string | null; aiPlanReason?: string | null } | null,
): string {
  if (!plan || plan.scheduleSource !== 'AI') return ''
  return plan.aiPlanReason?.trim() ?? ''
}

export type ReminderSemanticTone = 'soon' | 'pending' | 'overdue'

export interface ReminderSemanticInfo {
  tone: ReminderSemanticTone
  statusLabel: string
  relativeText: string
  timeLine: string
}

function formatMinuteSpan(absMinutes: number): string {
  if (absMinutes < 1) return '不到 1 分钟'
  if (absMinutes < 60) return `${Math.round(absMinutes)} 分钟`
  const hours = Math.floor(absMinutes / 60)
  const mins = Math.round(absMinutes % 60)
  if (hours < 24) {
    return mins === 0 ? `${hours} 小时` : `${hours} 小时 ${mins} 分`
  }
  const days = Math.floor(hours / 24)
  return `${days} 天`
}

/**
 * 提醒语义清洗：彻底屏蔽 POLL / WS / DELIVERED / SENT 等后端内部枚举，
 * 结合关联排程开始时间与触发时间输出友好中文状态与倒计时/超时说明。
 */
export function describeReminderSemantics(
  item: { triggerAt: string; planStart?: string | null; planEnd?: string | null },
  nowMs = Date.now(),
): ReminderSemanticInfo {
  const startDate = item.planStart ? new Date(item.planStart) : null
  const endDate = item.planEnd ? new Date(item.planEnd) : null
  const triggerDate = new Date(item.triggerAt)

  const validStart = startDate && !Number.isNaN(startDate.getTime()) ? startDate : null
  const validEnd = endDate && !Number.isNaN(endDate.getTime()) ? endDate : null
  const validTrigger = !Number.isNaN(triggerDate.getTime()) ? triggerDate : null

  const formatRangeOrSingle = (): string => {
    if (validStart) {
      const startText = formatShortTime(validStart.toISOString())
      if (validEnd) {
        const eh = String(validEnd.getHours()).padStart(2, '0')
        const em = String(validEnd.getMinutes()).padStart(2, '0')
        return `${startText}–${eh}:${em}`
      }
      return startText
    }
    return validTrigger ? `提醒于 ${formatShortTime(validTrigger.toISOString())}` : ''
  }

  const timeLine = formatRangeOrSingle()

  if (validStart) {
    const diffMin = (validStart.getTime() - nowMs) / 60_000
    if (diffMin > 0 && diffMin <= 30) {
      return {
        tone: 'soon',
        statusLabel: '即将开始',
        relativeText: `${formatMinuteSpan(diffMin)}后开始`,
        timeLine,
      }
    }
    if (diffMin > 30) {
      return {
        tone: 'pending',
        statusLabel: '待确认',
        relativeText: `${formatMinuteSpan(diffMin)}后开始`,
        timeLine,
      }
    }
    // 已到或超过开始时间
    if (validEnd && nowMs < validEnd.getTime()) {
      return {
        tone: 'soon',
        statusLabel: '进行中',
        relativeText: `已开始 ${formatMinuteSpan(-diffMin)}`,
        timeLine,
      }
    }
    return {
      tone: 'overdue',
      statusLabel: '已超时',
      relativeText: `已超时 ${formatMinuteSpan(-diffMin)}`,
      timeLine,
    }
  }

  // 无关联排程时间时，按触发时间判断相对说明
  if (validTrigger) {
    const diffMin = (validTrigger.getTime() - nowMs) / 60_000
    if (diffMin > 0) {
      return {
        tone: 'soon',
        statusLabel: '即将开始',
        relativeText: `${formatMinuteSpan(diffMin)}后触发`,
        timeLine,
      }
    }
    if (-diffMin > 15) {
      return {
        tone: 'overdue',
        statusLabel: '已超时',
        relativeText: `已超时 ${formatMinuteSpan(-diffMin)}`,
        timeLine,
      }
    }
    return {
      tone: 'pending',
      statusLabel: '待确认',
      relativeText: -diffMin < 1 ? '刚刚到达' : `${formatMinuteSpan(-diffMin)}前提醒`,
      timeLine,
    }
  }

  return {
    tone: 'pending',
    statusLabel: '待确认',
    relativeText: '请确认安排',
    timeLine,
  }
}
