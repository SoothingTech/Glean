<script setup lang="ts">
import { computed, onMounted } from 'vue'
import { useRoute } from 'vue-router'
import { fetchConsent } from '@glean/shared/api/account'
import { CONSENT_LEVEL_LABELS } from '@glean/shared/constants/enums'
import { notifyError } from '@glean/shared/api/http'
import { useAuthStore } from '@glean/shared/stores/auth'
import { syncNativeFromState } from '@/native/gleanNative'

const route = useRoute()
const auth = useAuthStore()

const pageTitle = computed(() => (route.meta.title as string) || '拾零')

const levelChip = computed(() => {
  if (!auth.level) return '未读取'
  return `${auth.level} ${CONSENT_LEVEL_LABELS[auth.level] ?? ''}`.trim()
})

onMounted(async () => {
  try {
    await auth.loadMe()
    try {
      const consent = await fetchConsent()
      await auth.refreshLevel(consent.level)
      await syncNativeFromState({
        level: consent.level,
        notifyApps: Array.isArray(consent.scope?.notifyApps) ? consent.scope.notifyApps : [],
      })
    } catch {
      await syncNativeFromState({ level: auth.level })
    }
  } catch (error) {
    notifyError(error)
  }
})
</script>

<template>
  <div class="mobile-shell">
    <van-nav-bar :title="pageTitle" fixed placeholder safe-area-inset-top>
      <template #left>
        <span class="shell-brand">拾零</span>
      </template>
      <template #right>
        <RouterLink to="/me" class="glean-chip glean-chip--pine">
          {{ levelChip }}
        </RouterLink>
      </template>
    </van-nav-bar>

    <main class="mobile-shell__body">
      <RouterView />
    </main>

    <van-tabbar route fixed safe-area-inset-bottom>
      <van-tabbar-item replace to="/inbox" icon="orders-o">收件箱</van-tabbar-item>
      <van-tabbar-item replace to="/schedule" icon="calendar-o">日程</van-tabbar-item>
      <van-tabbar-item replace to="/ingest" icon="add-square">投递</van-tabbar-item>
      <van-tabbar-item replace to="/me" icon="user-o">我的</van-tabbar-item>
    </van-tabbar>
  </div>
</template>

<style scoped>
.mobile-shell {
  min-height: 100vh;
  background: var(--surface);
}

.shell-brand {
  font-family: var(--font-display);
  font-size: 16px;
  color: var(--pine);
  letter-spacing: 0.08em;
}
</style>
