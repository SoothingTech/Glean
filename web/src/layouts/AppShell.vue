<script setup lang="ts">
import { onBeforeUnmount, onMounted } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useAuthStore } from '@/stores/auth'
import { notifyError } from '@/api/http'
import { sendDeviceHeartbeat } from '@/api/account'
import { useClientConfigStore } from '@/stores/clientConfig'
import logoGlean from '@/assets/logo-glean.png'

const auth = useAuthStore()
const clientConfig = useClientConfigStore()
const router = useRouter()
const route = useRoute()

const primaryNav = [
  { name: 'calendar', label: '我的日程' },
  { name: 'arrange', label: '日程安排' },
  { name: 'inbox', label: '待办信箱' },
  { name: 'ingest', label: '信息采集' },
  { name: 'consent', label: '权限控制' },
] as const

const HEARTBEAT_INTERVAL_MS = 60_000
let heartbeatTimer: ReturnType<typeof setInterval> | null = null

function heartbeat() {
  if (!auth.signedIn) return
  // 心跳失败不打扰用户：恢复可见或下次定时会重试
  void sendDeviceHeartbeat().catch(() => {})
}

function onVisibilityChange() {
  if (document.visibilityState === 'visible') heartbeat()
}

onMounted(async () => {
  heartbeat()
  heartbeatTimer = setInterval(heartbeat, HEARTBEAT_INTERVAL_MS)
  document.addEventListener('visibilitychange', onVisibilityChange)
  try {
    await auth.loadMe()
  } catch (error) {
    notifyError(error)
  }
  // 特性开关与上限：失败静默，页面按「未声明即可用」处理
  void clientConfig.load()
})

onBeforeUnmount(() => {
  if (heartbeatTimer) clearInterval(heartbeatTimer)
  document.removeEventListener('visibilitychange', onVisibilityChange)
})

async function signOut() {
  await auth.signOut()
  void router.replace({ name: 'login' })
}
</script>

<template>
  <div class="shell">
    <aside class="shell__side">
      <RouterLink :to="{ name: 'calendar' }" class="shell__brand-wrap" aria-label="拾零 Glean">
        <img class="shell__brand" :src="logoGlean" alt="拾零 Glean" />
      </RouterLink>

      <nav class="nav" aria-label="主导航">
        <RouterLink
          v-for="item in primaryNav"
          :key="item.name"
          :to="{ name: item.name }"
          class="nav__item"
          :class="{ 'is-active': route.name === item.name }"
        >
          <svg
            v-if="item.name === 'calendar'"
            class="nav__icon"
            viewBox="0 0 24 24"
            fill="none"
            stroke="currentColor"
            stroke-width="1.8"
            stroke-linecap="round"
            stroke-linejoin="round"
            aria-hidden="true"
          >
            <rect x="3" y="4" width="18" height="17" rx="3" />
            <path d="M8 2v4M16 2v4M3 10h18" />
          </svg>
          <svg
            v-else-if="item.name === 'arrange'"
            class="nav__icon"
            viewBox="0 0 24 24"
            fill="none"
            stroke="currentColor"
            stroke-width="1.8"
            stroke-linecap="round"
            stroke-linejoin="round"
            aria-hidden="true"
          >
            <line x1="4" y1="6" x2="20" y2="6" />
            <circle cx="9" cy="6" r="2" fill="currentColor" stroke="none" />
            <line x1="4" y1="12" x2="20" y2="12" />
            <circle cx="15" cy="12" r="2" fill="currentColor" stroke="none" />
            <line x1="4" y1="18" x2="20" y2="18" />
            <circle cx="11" cy="18" r="2" fill="currentColor" stroke="none" />
          </svg>
          <svg
            v-else-if="item.name === 'inbox'"
            class="nav__icon"
            viewBox="0 0 24 24"
            fill="none"
            stroke="currentColor"
            stroke-width="1.8"
            stroke-linecap="round"
            stroke-linejoin="round"
            aria-hidden="true"
          >
            <path d="M9 5H7a2 2 0 0 0-2 2v12a2 2 0 0 0 2 2h10a2 2 0 0 0 2-2V7a2 2 0 0 0-2-2h-2" />
            <rect x="9" y="3" width="6" height="4" rx="1" />
            <path d="M9 12l2 2 4-4" />
          </svg>
          <svg
            v-else-if="item.name === 'ingest'"
            class="nav__icon"
            viewBox="0 0 24 24"
            fill="none"
            stroke="currentColor"
            stroke-width="1.8"
            stroke-linecap="round"
            stroke-linejoin="round"
            aria-hidden="true"
          >
            <rect x="3" y="4" width="18" height="16" rx="3" />
            <path d="M3 13h5l2 3h4l2-3h5" />
          </svg>
          <svg
            v-else
            class="nav__icon"
            viewBox="0 0 24 24"
            fill="none"
            stroke="currentColor"
            stroke-width="1.8"
            stroke-linecap="round"
            stroke-linejoin="round"
            aria-hidden="true"
          >
            <path d="M12 3l7 3v5c0 4.5-3 8.2-7 10-4-1.8-7-5.5-7-10V6l7-3z" />
            <path d="M9.5 12l2 2 3.5-3.5" />
          </svg>
          <span>{{ item.label }}</span>
        </RouterLink>
      </nav>

      <div class="shell__side-bottom">
        <RouterLink
          :to="{ name: 'devices' }"
          class="nav__item"
          :class="{ 'is-active': route.name === 'devices' }"
        >
          <svg
            class="nav__icon"
            viewBox="0 0 24 24"
            fill="none"
            stroke="currentColor"
            stroke-width="1.8"
            stroke-linecap="round"
            stroke-linejoin="round"
            aria-hidden="true"
          >
            <rect x="3" y="4" width="18" height="12" rx="2" />
            <path d="M8 20h8M12 16v4" />
          </svg>
          <span>设备管理</span>
        </RouterLink>

        <button type="button" class="nav__item nav__item--danger" @click="signOut">
          <svg
            class="nav__icon"
            viewBox="0 0 24 24"
            fill="none"
            stroke="currentColor"
            stroke-width="1.8"
            stroke-linecap="round"
            stroke-linejoin="round"
            aria-hidden="true"
          >
            <path d="M9 21H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h4" />
            <polyline points="16 17 21 12 16 7" />
            <line x1="21" y1="12" x2="9" y2="12" />
          </svg>
          <span>退出登录</span>
        </button>
      </div>
    </aside>

    <main class="shell__main">
      <div
        class="shell__content"
        :class="{ 'shell__content--wide': route.name === 'calendar' || route.name === 'arrange' }"
      >
        <RouterView />
      </div>
    </main>
  </div>
</template>