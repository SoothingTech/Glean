import { api } from './http'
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
