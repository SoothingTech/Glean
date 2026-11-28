<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { listDevices, revokeDevice } from '@/api/account'
import { notifyError } from '@/api/http'
import { useFilteredAudit } from '@/composables/useFilteredAudit'
import { useAuthStore } from '@/stores/auth'
import { formatDateTime } from '@/utils/format'
import type { AuditItem, DeviceView } from '@/types/api'

type AuditFilterType = 'all' | 'login' | 'logout'

const ACTION_CONFIG: Record<string, { label: string; dotClass: string }> = {
  'auth.login': { label: '设备登录', dotClass: '' },
  'auth.logout': { label: '主动登出', dotClass: 'audit-row__dot--muted' },
  'device.revoke': { label: '强制下线', dotClass: 'audit-row__dot--warn' },
}

const auth = useAuthStore()
const devices = ref<DeviceView[]>([])
const loading = ref(true)
const auditFilter = ref<AuditFilterType>('all')

const {
  items: auditItems,
  cursor: auditCursor,
  loading: auditLoading,
  loadingMore: auditLoadingMore,
  load: loadDeviceAudit,
  setActionFilter,
} = useFilteredAudit(['auth.login', 'auth.logout', 'device.revoke'], 10)

const onlineCount = computed(() => devices.value.filter((d) => !d.revokedAt).length)

function isAndroidPlatform(platform: string | null): boolean {
  return Boolean(platform && platform.toLowerCase().includes('android'))
}

function isCurrentDevice(row: DeviceView): boolean {
  return Boolean(auth.me?.deviceId && row.id === auth.me.deviceId)
}

function selectAuditFilter(type: AuditFilterType) {
  auditFilter.value = type
  if (type === 'login') {
    setActionFilter(['auth.login'])
  } else if (type === 'logout') {
    setActionFilter(['auth.logout', 'device.revoke'])
  } else {
    setActionFilter(['auth.login', 'auth.logout', 'device.revoke'])
  }
}

function auditMeta(action: string) {
  return ACTION_CONFIG[action] ?? { label: action, dotClass: 'audit-row__dot--muted' }
}

function auditDetail(item: AuditItem): string {
  const deviceId = item.payload?.deviceId as string | undefined
  const platform = item.payload?.platform as string | undefined
  const parts: string[] = []
  if (deviceId) parts.push(`设备 ${deviceId}`)
  if (platform) parts.push(platform)
  return parts.join(' · ')
}

async function loadDevicesList() {
  loading.value = true
  try {
    devices.value = await listDevices()
  } catch (error) {
    notifyError(error)
  } finally {
    loading.value = false
  }
}

async function revoke(row: DeviceView) {
  try {
    await ElMessageBox.confirm(
      '下线后，这台设备需要重新登录才能继续使用。',
      `下线 ${row.id}`,
      { confirmButtonText: '下线', cancelButtonText: '取消', type: 'warning' },
    )
  } catch {
    return
  }
  try {
    await revokeDevice(row.id)
    ElMessage.success('已下线')
    await Promise.all([loadDevicesList(), loadDeviceAudit(true)])
  } catch (error) {
    notifyError(error)
  }
}

onMounted(async () => {
  await Promise.all([loadDevicesList(), loadDeviceAudit(true)])
})
</script>

<template>
  <section>
    <!-- 页头区 -->
    <header class="page-head">
      <div>
        <h1 class="page-head__title">设备管理</h1>
        <p class="page-head__sub">
          登录过的设备都在这里；下线一台设备，它的令牌会立刻失效，不必等过期
        </p>
      </div>
      <div class="page-head__extra">
        <span class="pill pill--brand">
          <span class="pill__dot" />
          {{ onlineCount }} 台设备在线
        </span>
      </div>
    </header>

    <!-- 已登录设备列表 -->
    <div class="g-card">
      <div class="g-card__head" style="margin-bottom: 14px">
        <h2 class="g-card__title">已登录设备</h2>
      </div>

      <el-table
        v-loading="loading"
        :data="devices"
        class="device-table"
        style="width: 100%"
        empty-text="还没有已登录设备"
      >
        <el-table-column label="设备" min-width="230">
          <template #default="{ row }">
            <div class="device-cell">
              <span class="device-icon-box" aria-hidden="true">
                <svg
                  v-if="isAndroidPlatform(row.platform)"
                  width="16"
                  height="16"
                  viewBox="0 0 24 24"
                  fill="none"
                  stroke="currentColor"
                  stroke-width="1.8"
                  stroke-linecap="round"
                  stroke-linejoin="round"
                >
                  <rect x="6" y="2" width="12" height="20" rx="2.5" />
                  <path d="M11 18h2" />
                </svg>
                <svg
                  v-else
                  width="16"
                  height="16"
                  viewBox="0 0 24 24"
                  fill="none"
                  stroke="currentColor"
                  stroke-width="1.8"
                  stroke-linecap="round"
                  stroke-linejoin="round"
                >
                  <rect x="3" y="4" width="18" height="12" rx="2" />
                  <path d="M8 20h8M12 16v4" />
                </svg>
              </span>
              <span class="mono" style="font-weight: 600; color: var(--ink)">{{ row.id }}</span>
              <span v-if="isCurrentDevice(row)" class="pill pill--brand">当前设备</span>
            </div>
          </template>
        </el-table-column>

        <el-table-column label="平台" width="130">
          <template #default="{ row }">
            <span class="pill">{{ row.platform ?? '未知' }}</span>
          </template>
        </el-table-column>

        <el-table-column label="最近在线" min-width="190">
          <template #default="{ row }">
            <span class="mono" style="font-size: 12.5px; color: var(--muted)">
              {{ formatDateTime(row.lastSeenAt) }}
            </span>
          </template>
        </el-table-column>

        <el-table-column label="状态" width="120">
          <template #default="{ row }">
            <span class="pill" :class="{ 'pill--brand': !row.revokedAt }">
              <span v-if="!row.revokedAt" class="pill__dot" />
              {{ row.revokedAt ? '已下线' : '在线' }}
            </span>
          </template>
        </el-table-column>

        <el-table-column label="操作" width="100" align="right">
          <template #default="{ row }">
            <button
              type="button"
              class="btn-text-danger"
              :disabled="Boolean(row.revokedAt)"
              @click="revoke(row)"
            >
              下线
            </button>
          </template>
        </el-table-column>
      </el-table>
    </div>

    <!-- 登录与登出记录 -->
    <div class="g-card">
      <div class="g-card__head">
        <div>
          <h2 class="g-card__title">登录与登出记录</h2>
          <p class="g-card__sub">按时间倒序展示各终端登录、登出与强制下线记录</p>
        </div>

        <div class="channel-tabs" role="tablist" aria-label="记录类型筛选">
          <button
            type="button"
            class="channel-tab"
            :class="{ 'is-active': auditFilter === 'all' }"
            @click="selectAuditFilter('all')"
          >
            全部
          </button>
          <button
            type="button"
            class="channel-tab"
            :class="{ 'is-active': auditFilter === 'login' }"
            @click="selectAuditFilter('login')"
          >
            登录
          </button>
          <button
            type="button"
            class="channel-tab"
            :class="{ 'is-active': auditFilter === 'logout' }"
            @click="selectAuditFilter('logout')"
          >
            登出与下线
          </button>
        </div>
      </div>

      <el-empty
        v-if="!auditLoading && auditItems.length === 0"
        description="暂无相关终端记录"
      />

      <ul v-else class="audit-list">
        <li v-for="item in auditItems" :key="item.id" class="audit-row">
          <span class="audit-row__dot" :class="auditMeta(item.action).dotClass" />
          <span class="audit-row__time">{{ formatDateTime(item.createdAt) }}</span>
          <div class="audit-row__body">
            <span class="audit-row__title">{{ auditMeta(item.action).label }}</span>
            <span v-if="auditDetail(item)" class="audit-row__detail mono">
              {{ auditDetail(item) }}
            </span>
          </div>
          <span class="audit-row__code">{{ item.action }}</span>
        </li>
      </ul>

      <div v-if="auditCursor" class="actions">
        <el-button :loading="auditLoadingMore" @click="loadDeviceAudit(false)">
          加载更多
        </el-button>
      </div>
    </div>
  </section>
</template>
