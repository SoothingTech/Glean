import { api } from './http'

/** 提醒（5.7.3.6）：已投递待确认的提醒 + 稍后提醒 + 确认 + 全部已读 */
export interface ReminderItem {
  id: string
  planId: string | null
  taskId: string
  triggerAt: string
  channel: string
  state: string
  result: string | null
  taskTitle?: string | null
  taskType?: string | null
  taskTypeLabel?: string | null
  planStart?: string | null
  planEnd?: string | null
  place?: string | null
  sourceSnippet?: string | null
}

/** 重连补发：默认取最近 7 天「已投递未确认」的提醒 */
export function fetchPendingReminders(since?: string): Promise<ReminderItem[]> {
  return api<ReminderItem[]>({
    url: '/reminders/pending',
    method: 'get',
    params: since ? { since } : {},
  })
}

/** 延期：传绝对时间，服务端会取消当前提醒并按新时刻重登记 */
export function snoozeReminder(id: string, snoozeUntil: string): Promise<ReminderItem> {
  return api<ReminderItem>({
    url: '/reminders/' + id + '/snooze',
    method: 'post',
    params: { snoozeUntil },
  })
}

/** 确认收到；result 可选 ACKED / IGNORED */
export function ackReminder(id: string, result: 'ACKED' | 'IGNORED' = 'ACKED'): Promise<ReminderItem> {
  return api<ReminderItem>({
    url: '/reminders/' + id + '/ack',
    method: 'post',
    params: { result },
  })
}

/** 全部已读：一键确认当前用户所有待确认提醒 */
export function ackAllReminders(since?: string): Promise<{ ackedCount: number }> {
  return api<{ ackedCount: number }>({
    url: '/reminders/ack-all',
    method: 'post',
    params: since ? { since } : {},
  })
}
