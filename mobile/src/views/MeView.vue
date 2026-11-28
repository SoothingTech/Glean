<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { showConfirmDialog, showDialog, showToast } from 'vant'
import { fetchConsent, updateConsent } from '@glean/shared/api/account'
import { ingestNotificationBatch } from '@glean/shared/api/ingest'
import { notifyError } from '@glean/shared/api/http'
import { useAuthStore } from '@glean/shared/stores/auth'
import type { ConsentLevel } from '@glean/shared/types/api'
import ServerConfigDialog from '@/components/ServerConfigDialog.vue'
import { serverOriginState } from '@/config/server'
import {
  PRESET_NOTIFY_APPS,
  checkNotificationListenerPermission,
  clearNativeSync,
  fetchNativeNotificationLogs,
  isL3OrAbove,
  isNativeAndroid,
  openNotificationListenerSettings,
  requestPostNotificationsPermission,
  syncNativeFromState,
  triggerLocalNotification,
  type NativeNotificationLog,
} from '@/native/gleanNative'

const router = useRouter()
const auth = useAuthStore()

const LEVELS: Array<{ code: ConsentLevel; name: string; desc: string; order: number }> = [
  { code: 'L0', name: '关闭', desc: '停止一切采集，已有记录保留', order: 0 },
  { code: 'L1', name: '手动投递', desc: '文本粘贴、截图识别（默认存图）与语音转写', order: 1 },
  { code: 'L2', name: '机器人会话', desc: 'L1 + QQ / 微信会话回调', order: 2 },
  { code: 'L3', name: '通知感知', desc: 'L2 + Android 白名单通知栏监听', order: 3 },
]

const currentLevel = ref<ConsentLevel>('L1')
const selectedLevel = ref<ConsentLevel>('L1')
const updatedAt = ref<string | null>(null)
const loadingConsent = ref(true)
const savingConsent = ref(false)

const scope = reactive({
  notifyApps: [] as string[],
  qqGroups: [] as string[],
  quietHours: ['23:00', '07:00'] as string[],
})

const customPkgInput = ref('')
const showServerDialog = ref(false)
const toolboxOpen = ref<string[]>([])
const geofenceTriggeredAt = ref<string | null>(null)
const sendingMockNotify = ref(false)

const nativeMode = isNativeAndroid()
const listenerGranted = ref(false)
const postNotifGranted = ref(false)
const nativeLogs = ref<NativeNotificationLog[]>([])

const customPackages = computed(() => {
  const presetSet = new Set(PRESET_NOTIFY_APPS.map((item) => item.pkg))
  return scope.notifyApps.filter((pkg) => !presetSet.has(pkg))
})

const isDowngrade = computed(() => {
  const curOrder = LEVELS.find((l) => l.code === currentLevel.value)?.order ?? 1
  const selOrder = LEVELS.find((l) => l.code === selectedLevel.value)?.order ?? 1
  return selOrder < curOrder
})

function downgradeHint(): string {
  const curOrder = LEVELS.find((l) => l.code === currentLevel.value)?.order ?? 1
  const selOrder = LEVELS.find((l) => l.code === selectedLevel.value)?.order ?? 1
  if (selOrder >= curOrder) return ''
  const effects: string[] = []
  if (curOrder >= 3 && selOrder < 3) {
    effects.push(`将立即停止 ${scope.notifyApps.length || '所有'} 个应用的端侧通知监听`)
  }
  if (curOrder >= 2 && selOrder < 2) {
    effects.push(`将断开 ${scope.qqGroups.length || '全部'} 个群聊机器人采集`)
  }
  if (selOrder === 0) {
    effects.push('将关闭手动投递入口')
  }
  return effects.join('；')
}

function generateRequestId(): string {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    return crypto.randomUUID()
  }
  return `c-${Date.now()}-${Math.random().toString(36).slice(2, 10)}`
}

async function loadConsent() {
  loadingConsent.value = true
  try {
    const view = await fetchConsent()
    currentLevel.value = view.level
    selectedLevel.value = view.level
    updatedAt.value = view.updatedAt
    scope.notifyApps = Array.isArray(view.scope?.notifyApps) ? [...view.scope.notifyApps] : []
    scope.qqGroups = Array.isArray(view.scope?.qqGroups) ? [...view.scope.qqGroups] : []
    scope.quietHours =
      Array.isArray(view.scope?.quietHours) && view.scope.quietHours.length === 2
        ? [...view.scope.quietHours]
        : ['23:00', '07:00']
    await syncNativeFromState({ level: view.level, notifyApps: scope.notifyApps })
  } catch (error) {
    notifyError(error)
  } finally {
    loadingConsent.value = false
  }
}

async function refreshNativeStatus() {
  const [listener, postNotif, logs] = await Promise.all([
    checkNotificationListenerPermission(),
    requestPostNotificationsPermission(),
    fetchNativeNotificationLogs(),
  ])
  listenerGranted.value = listener.granted
  postNotifGranted.value = postNotif.granted
  nativeLogs.value = logs
}

function addCustomPackage() {
  const pkg = customPkgInput.value.trim()
  if (!pkg) return
  if (!/^[a-zA-Z0-9_]+(\.[a-zA-Z0-9_]+)+$/.test(pkg)) {
    showToast('请输入合法的 Android 包名，例如 com.example.app')
    return
  }
  if (!scope.notifyApps.includes(pkg)) {
    scope.notifyApps.push(pkg)
  }
  customPkgInput.value = ''
}

function removePackage(pkg: string) {
  scope.notifyApps = scope.notifyApps.filter((item) => item !== pkg)
}

async function saveConsent() {
  if (isDowngrade.value) {
    try {
      await showConfirmDialog({
        title: `确认从 ${currentLevel.value} 降级到 ${selectedLevel.value}？`,
        message: downgradeHint() || '降级将立即停止对应采集源并清理相关触发器。',
        confirmButtonText: '确认降级',
        cancelButtonText: '取消',
      })
    } catch {
      return
    }
  }

  savingConsent.value = true
  try {
    const result = await updateConsent(
      selectedLevel.value,
      {
        notifyApps: scope.notifyApps,
        qqGroups: scope.qqGroups,
        quietHours: scope.quietHours,
      },
      generateRequestId(),
    )
    await auth.refreshLevel(result.level)
    await loadConsent()

    if (result.revoked.groups > 0 || result.revoked.apps > 0) {
      await showDialog({
        title: `已调整为 ${result.level}`,
        message: `撤回影响面：已断开 ${result.revoked.groups} 个群、停止 ${result.revoked.apps} 个应用的通知监听。`,
        confirmButtonText: '知道了',
      })
    } else {
      showToast(`已保存：${result.level}`)
    }
  } catch (error) {
    notifyError(error)
  } finally {
    savingConsent.value = false
  }
}

async function handleOpenListenerSettings() {
  const opened = await openNotificationListenerSettings()
  if (!opened) {
    showToast('请在 Android 真机中打开系统「通知使用权」设置页')
  }
}

async function handleRequestPostNotif() {
  const res = await requestPostNotificationsPermission()
  postNotifGranted.value = res.granted
  if (!res.nativeSupported) {
    showToast('浏览器预览模式无需系统通知权限')
    return
  }
  showToast(res.granted ? '通知发送权限已就绪' : '请在系统设置中允许通知弹窗权限')
}

async function demoTestLocalNotification() {
  const res = await triggerLocalNotification(
    '拾零 · 待办提醒',
    '周五下午三点前到南区菜鸟驿站取快递，取件码 8-2-1234',
  )
  if (res.mode === 'android') {
    showToast('已发送 Android 系统本地通知')
  }
}

async function demoTriggerGeofence() {
  geofenceTriggeredAt.value = new Date().toLocaleTimeString('zh-CN')
  const res = await triggerLocalNotification(
    '顺路提醒 · 已进入南区菜鸟驿站范围',
    '距离驿站约 80m：别忘了取快递（取件码 8-2-1234），驿站 17:00 关门',
  )
  if (res.mode === 'android') {
    showToast('已触发菜鸟驿站地理围栏本地通知')
  }
}

async function demoUploadNotificationBatch() {
  sendingMockNotify.value = true
  try {
    const targetPkg = scope.notifyApps[0] || 'com.taobao.taobao'
    const res = await ingestNotificationBatch(
      [
        {
          appPackage: targetPkg,
          appName: '菜鸟裹裹',
          title: '取件通知',
          text: '您的包裹已到南区菜鸟驿站，取件码 6-1-4092，请今天 21:00 前取件',
          senderId: 'cainiao',
          notificationId: `demo-${Date.now()}`,
          capturedAt: new Date().toISOString(),
        },
      ],
      generateRequestId(),
    )
    showToast(`模拟上报完成：入库 ${res.acceptedCount} 条，去重 ${res.dedupedCount} 条，过滤 ${res.scopeFilteredCount} 条`)
  } catch (error) {
    notifyError(error)
  } finally {
    sendingMockNotify.value = false
  }
}

async function handleSignOut() {
  try {
    await showConfirmDialog({
      title: '退出登录',
      message: '退出后将注销当前设备令牌，并自动关闭端侧通知上报。',
    })
  } catch {
    return
  }
  await auth.signOut()
  await clearNativeSync()
  void router.replace({ name: 'login' })
}

onMounted(async () => {
  await Promise.all([loadConsent(), refreshNativeStatus()])
})
</script>

<template>
  <div class="glean-page">
    <section class="glean-card">
      <div class="glean-card__head">
        <div>
          <h2 class="glean-card__title">当前设备与连接</h2>
          <p class="glean-card__sub">
            设备：<span class="glean-mono">{{ auth.me?.deviceId ?? '读取中' }}</span>（ANDROID）
          </p>
        </div>
        <van-button size="small" plain type="danger" @click="handleSignOut">退出登录</van-button>
      </div>

      <div class="conn-row" @click="showServerDialog = true">
        <span class="conn-row__label">后端地址</span>
        <span class="glean-mono conn-row__val">
          {{ serverOriginState || '本地代理 (/api/v1)' }}
        </span>
        <span class="conn-row__act">切换</span>
      </div>
    </section>

    <section class="glean-card">
      <div class="glean-card__head">
        <div>
          <h2 class="glean-card__title">分级授权（L0–L3）</h2>
          <p class="glean-card__sub">
            累进式授权：选 L3 同时拥有 L1–L2 能力；调低级别会立即撤回对应采集。
          </p>
        </div>
        <span class="glean-chip glean-chip--pine">当前 {{ currentLevel }}</span>
      </div>

      <div class="level-list">
        <button
          v-for="item in LEVELS"
          :key="item.code"
          type="button"
          class="level-row"
          :class="{ 'is-active': selectedLevel === item.code }"
          @click="selectedLevel = item.code"
        >
          <span class="level-row__code">{{ item.code }}</span>
          <span class="level-row__info">
            <span class="level-row__name">{{ item.name }}</span>
            <span class="level-row__desc">{{ item.desc }}</span>
          </span>
          <van-icon
            :name="selectedLevel === item.code ? 'checked' : 'circle'"
            :color="selectedLevel === item.code ? '#1e4e45' : '#cdd4d2'"
            size="18"
          />
        </button>
      </div>

      <p v-if="isDowngrade" class="downgrade-tip">
        提示：{{ downgradeHint() }}
      </p>
    </section>

    <section class="glean-card">
      <div class="glean-card__head">
        <div>
          <h2 class="glean-card__title">端侧通知监听（L3）</h2>
          <p class="glean-card__sub">
            仅在本地关键词初筛命中后上报后端，闲聊通知不出设备。
          </p>
        </div>
        <span
          class="glean-chip"
          :class="isL3OrAbove(selectedLevel) ? 'glean-chip--pine' : 'glean-chip--muted'"
        >
          {{ isL3OrAbove(selectedLevel) ? 'L3 已选开启' : '未到 L3 级别' }}
        </span>
      </div>

      <div class="perm-box">
        <div class="perm-item">
          <div>
            <div class="perm-item__title">通知栏监听权限（NotificationListener）</div>
            <div class="perm-item__sub">
              {{
                nativeMode
                  ? listenerGranted
                    ? '已开启系统通知使用权'
                    : '尚未开启，请在系统设置中勾选「拾零」'
                  : '浏览器预览模式（安装 APK 后可检测真实系统权限）'
              }}
            </div>
          </div>
          <div class="perm-item__btns">
            <van-button size="mini" plain @click="refreshNativeStatus">刷新</van-button>
            <van-button size="mini" type="primary" @click="handleOpenListenerSettings">
              去系统设置
            </van-button>
          </div>
        </div>

        <div class="perm-item">
          <div>
            <div class="perm-item__title">系统本地通知权限（Android 13+）</div>
            <div class="perm-item__sub">
              {{
                nativeMode
                  ? postNotifGranted
                    ? '已允许发送系统通知'
                    : '需要弹窗权限以展示本地待办提醒'
                  : '浏览器预览模式使用页面顶部提示条模拟'
              }}
            </div>
          </div>
          <van-button size="mini" plain type="primary" @click="handleRequestPostNotif">
            检查授权
          </van-button>
        </div>
      </div>

      <div class="whitelist-head">
        <span class="whitelist-title">监听应用白名单（留空代表不限来源）</span>
      </div>

      <van-checkbox-group v-model="scope.notifyApps" class="app-checks">
        <div v-for="app in PRESET_NOTIFY_APPS" :key="app.pkg" class="app-check-item">
          <van-checkbox :name="app.pkg" shape="square">
            <span class="app-check-name">{{ app.name }}</span>
            <span class="app-check-pkg glean-mono">{{ app.pkg }}</span>
          </van-checkbox>
        </div>
      </van-checkbox-group>

      <div v-if="customPackages.length > 0" class="custom-pkgs">
        <van-tag
          v-for="pkg in customPackages"
          :key="pkg"
          closeable
          plain
          type="primary"
          @close="removePackage(pkg)"
        >
          {{ pkg }}
        </van-tag>
      </div>

      <div class="add-pkg-row">
        <van-field
          v-model="customPkgInput"
          placeholder="补充其他包名，如 com.xiaomi.market"
          class="add-pkg-input"
        />
        <van-button size="small" plain type="primary" @click="addCustomPackage">添加</van-button>
      </div>

      <van-button
        type="primary"
        block
        round
        style="margin-top: 16px"
        :loading="savingConsent"
        :disabled="loadingConsent"
        @click="saveConsent"
      >
        保存授权与白名单
      </van-button>
    </section>

    <section v-if="nativeLogs.length > 0" class="glean-card">
      <div class="glean-card__head">
        <h3 class="glean-card__title">最近端侧监听命中日志</h3>
        <van-button size="mini" plain @click="refreshNativeStatus">刷新</van-button>
      </div>
      <div class="native-logs">
        <div v-for="log in nativeLogs" :key="log.id" class="native-log-item">
          <div class="native-log-top">
            <span class="glean-mono">{{ log.appPackage }}</span>
            <span class="glean-chip" :class="log.reported ? 'glean-chip--pine' : 'glean-chip--muted'">
              {{ log.statusText }}
            </span>
          </div>
          <div class="native-log-body">{{ log.title ? `${log.title}：` : '' }}{{ log.text }}</div>
        </div>
      </div>
    </section>

    <van-collapse v-model="toolboxOpen" class="toolbox-collapse">
      <van-collapse-item name="demo" title="比赛演示工具箱（展开）" icon="cluster-o">
        <p class="glean-card__sub" style="margin-bottom: 12px">
          用于现场评委演示：无需依赖厂商推送或实地移动，一键触发真实 Android 本地系统通知与围栏模拟。
        </p>

        <div class="toolbox-btns">
          <van-button block plain type="primary" @click="demoTestLocalNotification">
            一键测试本地系统通知弹窗
          </van-button>
          <van-button block type="primary" @click="demoTriggerGeofence">
            模拟触发「进入菜鸟驿站地理围栏」提醒
          </van-button>
          <van-button
            block
            plain
            :loading="sendingMockNotify"
            @click="demoUploadNotificationBatch"
          >
            模拟端侧 L3 通知批量上报 (/ingest/notification)
          </van-button>
        </div>

        <div v-if="geofenceTriggeredAt" class="geofence-tip">
          已于 {{ geofenceTriggeredAt }} 模拟进入「南区菜鸟驿站（150m 围栏）」，并触发本地顺路提醒。
        </div>
      </van-collapse-item>
    </van-collapse>

    <ServerConfigDialog v-model:show="showServerDialog" />
  </div>
</template>

<style scoped>
.conn-row {
  margin-top: 12px;
  padding: 10px 12px;
  border-radius: 8px;
  background: var(--surface);
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 12px;
  cursor: pointer;
}

.conn-row__label {
  color: var(--muted);
  flex-shrink: 0;
}

.conn-row__val {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: var(--ink);
}

.conn-row__act {
  color: var(--pine);
  font-weight: 600;
}

.level-list {
  margin-top: 12px;
  border-top: 1px solid var(--line);
}

.level-row {
  width: 100%;
  display: grid;
  grid-template-columns: 36px 1fr auto;
  align-items: center;
  gap: 10px;
  padding: 11px 6px;
  border: 0;
  border-bottom: 1px solid var(--line);
  background: transparent;
  text-align: left;
  cursor: pointer;
}

.level-row.is-active {
  background: var(--pine-wash);
}

.level-row__code {
  font-family: var(--font-display);
  font-size: 15px;
  color: var(--pine);
}

.level-row__info {
  display: flex;
  flex-direction: column;
}

.level-row__name {
  font-size: 14px;
  font-weight: 600;
  color: var(--ink);
}

.level-row__desc {
  font-size: 11px;
  color: var(--muted);
}

.downgrade-tip {
  margin-top: 10px;
  padding: 8px 10px;
  border-radius: 8px;
  background: var(--warn-wash);
  color: var(--warn);
  font-size: 12px;
}

.perm-box {
  margin-top: 12px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.perm-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 10px 12px;
  border-radius: 8px;
  background: var(--surface);
}

.perm-item__title {
  font-size: 13px;
  font-weight: 600;
  color: var(--ink);
}

.perm-item__sub {
  margin-top: 2px;
  font-size: 11px;
  color: var(--muted);
}

.perm-item__btns {
  display: flex;
  gap: 6px;
  flex-shrink: 0;
}

.whitelist-head {
  margin-top: 14px;
  margin-bottom: 8px;
}

.whitelist-title {
  font-size: 13px;
  font-weight: 600;
  color: var(--ink);
}

.app-checks {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.app-check-item {
  padding: 8px 10px;
  border: 1px solid var(--line);
  border-radius: 8px;
}

.app-check-name {
  font-size: 13px;
  font-weight: 600;
  color: var(--ink);
  margin-right: 6px;
}

.app-check-pkg {
  font-size: 11px;
  color: var(--muted);
}

.custom-pkgs {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: 10px;
}

.add-pkg-row {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 10px;
}

.add-pkg-input {
  flex: 1;
  border: 1px solid var(--line);
  border-radius: 8px;
  padding: 6px 10px;
}

.native-logs {
  margin-top: 10px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.native-log-item {
  padding: 8px 10px;
  border-radius: 8px;
  background: var(--surface);
  font-size: 12px;
}

.native-log-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.native-log-body {
  margin-top: 4px;
  color: var(--ink-soft);
}

.toolbox-collapse {
  margin-top: 12px;
  border-radius: 10px;
  overflow: hidden;
  border: 1px solid var(--line);
}

.toolbox-btns {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.geofence-tip {
  margin-top: 10px;
  padding: 8px 10px;
  border-radius: 8px;
  background: var(--pine-wash);
  color: var(--pine);
  font-size: 12px;
}
</style>
