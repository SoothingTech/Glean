import { api } from './http'
import type { InboxItem, TaskDetail, ViewShell } from '../types/api'

/** 收件箱投影（只读） */
export function fetchInbox(status?: string, limit?: number): Promise<ViewShell<InboxItem>> {
  return api<ViewShell<InboxItem>>({
    url: '/views/inbox',
    method: 'get',
    params: { status, limit },
  })
}

/** 编辑字段；version 走 If-Match，冲突时后端返回 E5003 */
export function patchTask(
  taskId: string,
  body: { title?: string; type?: string; windowStart?: string; windowEnd?: string; deadline?: string },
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
