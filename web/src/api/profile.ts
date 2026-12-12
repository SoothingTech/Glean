import { api } from './http'
import type { UserProfileUpdate, UserProfileView } from '../types/api'

/** 读取当前用户的信息库（本机文件） */
export function fetchUserProfile(): Promise<UserProfileView> {
  return api({ url: '/profile', method: 'get' })
}

/** 保存信息库；只有大模型启用后才允许 enabled=true */
export function saveUserProfile(payload: UserProfileUpdate): Promise<UserProfileView> {
  return api({ url: '/profile', method: 'put', data: payload })
}

/** 清空信息库并关闭开关 */
export function deleteUserProfile(): Promise<UserProfileView> {
  return api({ url: '/profile', method: 'delete' })
}
