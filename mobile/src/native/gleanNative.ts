import { Capacitor, registerPlugin } from '@capacitor/core'
import { loadTokens } from '@glean/shared/api/http'
import type { ConsentLevel } from '@glean/shared/types/api'
import { showNotify } from 'vant'
import { getServerOrigin } from '@/config/server'

export interface NativeSyncPayload {
  token: string
  baseUrl: string
  enabled: boolean
  whitelistPackages: string[]
}

export interface NativeNotificationLog {
  id: string
  appPackage: string
  title: string
  text: string
  matchedKeyword?: string
  reported: boolean
  statusText: string
  capturedAt: string
}

export interface GleanNativePlugin {
  syncConfig(options: NativeSyncPayload): Promise<{ synced: boolean }>
  checkNotificationListenerPermission(): Promise<{ granted: boolean }>
  openNotificationListenerSettings(): Promise<void>
  requestPostNotificationsPermission(): Promise<{ granted: boolean }>
  showLocalNotification(options: {
    title: string
    body: string
  }): Promise<{ shown: boolean; notificationId?: number }>
  getRecentNotificationLogs(): Promise<{ logs: NativeNotificationLog[] }>
}

const GleanNative = registerPlugin<GleanNativePlugin>('GleanNative')

const NATIVE_CACHE_KEY = 'glean.nativeSyncCache'

export interface NotifyAppPreset {
  pkg: string
  name: string
  desc: string
}

export const PRESET_NOTIFY_APPS: NotifyAppPreset[] = [
  { pkg: 'com.tencent.mm', name: '微信', desc: '群聊与重要联系人通知' },
  { pkg: 'com.tencent.mobileqq', name: 'QQ', desc: '班级群 / 社团通知提醒' },
  { pkg: 'com.android.mms', name: '系统短信', desc: '快递取件码 / 银行与校园短信' },
  { pkg: 'com.google.android.apps.messaging', name: 'Google 信息', desc: '原生/国际版手机短信应用' },
  { pkg: 'com.taobao.taobao', name: '淘宝', desc: '物流包裹与菜鸟驿站通知' },
  { pkg: 'com.cainiao.wireless', name: '菜鸟', desc: '菜鸟驿站出库码与取件提醒' },
  { pkg: 'com.alibaba.android.rimet', name: '钉钉', desc: '课程打卡 / 审批与会议通知' },
  { pkg: 'com.eg.android.AlipayGphone', name: '支付宝', desc: '校园缴费 / 账单与预约通知' },
]

export function isNativeAndroid(): boolean {
  return Capacitor.isNativePlatform() && Capacitor.getPlatform() === 'android'
}

function readCachedConsent(): { level: ConsentLevel; notifyApps: string[] } {
  const raw = localStorage.getItem(NATIVE_CACHE_KEY)
  if (!raw) return { level: 'L1', notifyApps: [] }
  try {
    const parsed = JSON.parse(raw) as { level?: ConsentLevel; notifyApps?: string[] }
    return {
      level: parsed.level ?? 'L1',
      notifyApps: Array.isArray(parsed.notifyApps) ? parsed.notifyApps : [],
    }
  } catch {
    return { level: 'L1', notifyApps: [] }
  }
}

function saveCachedConsent(level: ConsentLevel, notifyApps: string[]): void {
  localStorage.setItem(NATIVE_CACHE_KEY, JSON.stringify({ level, notifyApps }))
}

export function isL3OrAbove(level: ConsentLevel | null | undefined): boolean {
  return level === 'L3'
}

/**
 * 将当前登录态、服务器地址、L3 授权开关和白名单包名同步给 Android 原生 SharedPreferences。
 * 退出登录或授权低于 L3 时自动关闭原生监听上报并清空 token。
 */
export async function syncNativeFromState(override?: {
  level?: ConsentLevel | null
  notifyApps?: string[]
}): Promise<{ synced: boolean }> {
  const cached = readCachedConsent()
  const level = override?.level ?? cached.level
  const notifyApps = override?.notifyApps ?? cached.notifyApps
  if (override?.level !== undefined || override?.notifyApps !== undefined) {
    saveCachedConsent(level, notifyApps)
  }

  const token = loadTokens()?.accessToken ?? ''
  const enabled = Boolean(token) && isL3OrAbove(level)
  const payload: NativeSyncPayload = {
    token: enabled || token ? token : '',
    baseUrl: getServerOrigin(),
    enabled,
    whitelistPackages: notifyApps,
  }

  if (!isNativeAndroid()) {
    return { synced: false }
  }
  try {
    return await GleanNative.syncConfig(payload)
  } catch {
    return { synced: false }
  }
}

export async function clearNativeSync(): Promise<void> {
  localStorage.removeItem(NATIVE_CACHE_KEY)
  if (!isNativeAndroid()) return
  try {
    await GleanNative.syncConfig({
      token: '',
      baseUrl: getServerOrigin(),
      enabled: false,
      whitelistPackages: [],
    })
  } catch {
    // 忽略未实现时的清理失败
  }
}

export async function checkNotificationListenerPermission(): Promise<{
  granted: boolean
  nativeSupported: boolean
}> {
  if (!isNativeAndroid()) {
    return { granted: false, nativeSupported: false }
  }
  try {
    const res = await GleanNative.checkNotificationListenerPermission()
    return { granted: Boolean(res.granted), nativeSupported: true }
  } catch {
    return { granted: false, nativeSupported: false }
  }
}

export async function openNotificationListenerSettings(): Promise<boolean> {
  if (!isNativeAndroid()) return false
  await GleanNative.openNotificationListenerSettings()
  return true
}

export async function requestPostNotificationsPermission(): Promise<{
  granted: boolean
  nativeSupported: boolean
}> {
  if (!isNativeAndroid()) {
    return { granted: false, nativeSupported: false }
  }
  try {
    const res = await GleanNative.requestPostNotificationsPermission()
    return { granted: Boolean(res.granted), nativeSupported: true }
  } catch {
    return { granted: false, nativeSupported: false }
  }
}

export async function triggerLocalNotification(title: string, body: string): Promise<{
  mode: 'android' | 'browser'
}> {
  if (isNativeAndroid()) {
    await GleanNative.showLocalNotification({ title, body })
    return { mode: 'android' }
  }

  showNotify({
    type: 'primary',
    background: '#1e4e45',
    color: '#ffffff',
    message: `${title}：${body}`,
    duration: 4000,
  })
  return { mode: 'browser' }
}

export async function fetchNativeNotificationLogs(): Promise<NativeNotificationLog[]> {
  if (!isNativeAndroid()) return []
  try {
    const res = await GleanNative.getRecentNotificationLogs()
    return Array.isArray(res.logs) ? res.logs : []
  } catch {
    return []
  }
}
