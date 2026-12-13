import { api } from './http'
import type { LlmConfigUpdate, LlmConfigView, LlmTestResult } from '../types/api'

/** 读取当前用户的本机大模型配置（密钥只返回掩码） */
export function fetchLlmConfig(): Promise<LlmConfigView> {
  return api({ url: '/llm/config', method: 'get' })
}

/** 保存本机配置；apiKey 留空表示保留已保存的 Key */
export function saveLlmConfig(payload: LlmConfigUpdate): Promise<LlmConfigView> {
  return api({ url: '/llm/config', method: 'put', data: payload })
}

/** 删除本机配置，回退到服务端环境变量（如有） */
export function deleteLlmConfig(): Promise<LlmConfigView> {
  return api({ url: '/llm/config', method: 'delete' })
}

/** 测试连接：不落盘 */
export function testLlmConfig(payload: LlmConfigUpdate): Promise<LlmTestResult> {
  return api({ url: '/llm/test', method: 'post', data: payload })
}
