import { api } from './http'

/** 客户端配置（5.9 / 5.7.3.7）。字段与后端 ClientConfigView 一一对应 */
export interface ClientConfig {
  /** 内容哈希：值不变则稳定，用于本地缓存判断 */
  version: string
  generatedAt: string
  features: Record<string, boolean>
  limits: Record<string, number>
  thresholds: Record<string, number>
  plan: Record<string, number>
  remind: Record<string, string | number>
}

/**
 * 拉取客户端配置。
 *
 * 约定：**特性开关只用于「关闭」**——后端没声明（undefined）时按可用处理，
 * 这样配置接口临时不可用也不会把功能藏起来；只有明确 false 才隐藏。
 */
export async function fetchClientConfig(): Promise<ClientConfig> {
  return api<ClientConfig>({ url: '/config/client', method: 'get' })
}