import { api, apiBlob } from './http'
import type { PlanItem } from '../types/api'

/** 区间内的当前方案 */
export function fetchPlans(from: string, to: string): Promise<PlanItem[]> {
  return api<PlanItem[]>({
    url: '/plans',
    method: 'get',
    params: { from, to },
  })
}

/** 全量重排 */
export function replan(): Promise<PlanItem[]> {
  return api<PlanItem[]>({ url: '/plans/replan', method: 'post' })
}

/** 单条重新排程：仅调整该条方案到下一个可用空闲时段，不扰动其他日程 */
export function replanSingle(planId: string): Promise<PlanItem> {
  return api<PlanItem>({ url: `/plans/${planId}/replan`, method: 'post' })
}

/** 改期：If-Match 版本号，冲突时后端返回 E5003 */
export function movePlan(
  planId: string,
  version: number,
  start: string,
  end: string,
): Promise<PlanItem> {
  return api<PlanItem>({
    url: `/plans/${planId}/move`,
    method: 'post',
    params: { start, end },
    headers: { 'If-Match': String(version) },
  })
}
/** 导出日历（ICS）：只包含当前方案，UID=plan.id，重复导出幂等 */
export function exportPlansIcs(from: string, to: string): Promise<Blob> {
  const query = new URLSearchParams({ from, to }).toString()
  return apiBlob(`/export/plans.ics?${query}`)
}
