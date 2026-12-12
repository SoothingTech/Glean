import { api } from './http'
import type {
  CalendarProjectionItem,
  InboxHistoryItem,
  InboxItem,
  TaskDetail,
  TaskPatchBody,
  ViewShell,
} from '../types/api'

/** 收件箱投影（只读） */
export function fetchInbox(status?: string, limit?: number): Promise<ViewShell<InboxItem>> {
  return api<ViewShell<InboxItem>>({
    url: '/views/inbox',
    method: 'get',
    params: { status, limit },
  })
}

/** 收件箱 7 天历史记录投影（AUTO = 最近自动入程，HANDLED = 人工已确认/已忽略） */
export function fetchInboxHistory(
  kind: 'AUTO' | 'HANDLED',
  days = 7,
  limit = 50,
): Promise<ViewShell<InboxHistoryItem>> {
  return api<ViewShell<InboxHistoryItem>>({
    url: '/views/inbox/history',
    method: 'get',
    params: { kind, days, limit },
  })
}

/** 日历投影（只读）：用于周/日视图顶部「全天 / 截止」横条补充纯截止与跨天事项 */
export function fetchCalendarView(
  from: string,
  to: string,
): Promise<ViewShell<CalendarProjectionItem>> {
  return api<ViewShell<CalendarProjectionItem>>({
    url: '/views/calendar',
    method: 'get',
    params: { from, to },
  })
}

/** 编辑字段；version 走 If-Match，冲突时后端返回 E5003 */
export function patchTask(
  taskId: string,
  body: TaskPatchBody,
  version: number,
): Promise<TaskDetail> {
  return api<TaskDetail>({
    url: `/tasks/${taskId}`,
    method: 'patch',
    data: body,
    headers: { 'If-Match': String(version) },
  })
}

function transition(taskId: string, action: 'confirm' | 'done' | 'cancel', version?: number) {
  return api<TaskDetail>({
    url: `/tasks/${taskId}/${action}`,
    method: 'post',
    headers: version === undefined ? {} : { 'If-Match': String(version) },
  })
}

export function confirmTask(taskId: string, version?: number) {
  return transition(taskId, 'confirm', version)
}

export function doneTask(taskId: string, version?: number) {
  return transition(taskId, 'done', version)
}

export function cancelTask(taskId: string, version?: number) {
  return transition(taskId, 'cancel', version)
}

/** 撤销最近一次写入（5 分钟内有效） */
export function undoTask(taskId: string): Promise<TaskDetail> {
  return api<TaskDetail>({ url: `/tasks/${taskId}/undo`, method: 'post' })
}

/** 撤回自动入程或恢复已忽略事项至收件箱（PENDING_CONFIRM） */
export function reopenTask(taskId: string, version?: number): Promise<TaskDetail> {
  return api<TaskDetail>({
    url: `/tasks/${taskId}/reopen`,
    method: 'post',
    headers: version === undefined ? {} : { 'If-Match': String(version) },
  })
}
