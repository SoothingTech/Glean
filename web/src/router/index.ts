import { createRouter, createWebHistory } from 'vue-router'
import { useAuthStore } from '@/stores/auth'
import { onUnauthorized } from '@/api/http'

const router = createRouter({
  history: createWebHistory(),
  routes: [
    {
      path: '/login',
      name: 'login',
      component: () => import('@/views/LoginView.vue'),
      meta: { public: true },
    },
    {
      path: '/',
      component: () => import('@/layouts/AppShell.vue'),
      children: [
        { path: '', redirect: '/calendar' },
        {
          path: 'inbox',
          name: 'inbox',
          component: () => import('@/views/InboxView.vue'),
        },
        {
          path: 'calendar',
          name: 'calendar',
          component: () => import('@/views/CalendarView.vue'),
        },
        {
          path: 'arrange',
          name: 'arrange',
          component: () => import('@/views/ScheduleArrangeView.vue'),
        },
        {
          path: 'ingest',
          name: 'ingest',
          component: () => import('@/views/IngestView.vue'),
        },
        {
          path: 'tasks/:id',
          name: 'task-detail',
          component: () => import('@/views/TaskDetailView.vue'),
        },
        {
          path: 'consent',
          name: 'consent',
          component: () => import('@/views/ConsentView.vue'),
        },
        {
          path: 'devices',
          name: 'devices',
          component: () => import('@/views/DevicesView.vue'),
        },
        { path: 'audit', redirect: '/ingest' },
      ],
    },
    { path: '/:pathMatch(.*)*', redirect: '/calendar' },
  ],
})

router.beforeEach((to) => {
  const auth = useAuthStore()
  if (!to.meta.public && !auth.signedIn) {
    return { name: 'login', query: to.fullPath === '/' ? {} : { redirect: to.fullPath } }
  }
  if (to.name === 'login' && auth.signedIn) {
    return { path: '/calendar' }
  }
  return true
})

// 记住每个页面上次滚动到的位置：离开时保存，回来时恢复。
const scrollPositions = new Map<string, number>()
let restoreToken = 0
let cancelRestore: (() => void) | null = null

// 关闭浏览器自带的返回滚动恢复，避免和下面的逻辑打架
if (typeof window !== 'undefined' && 'scrollRestoration' in window.history) {
  window.history.scrollRestoration = 'manual'
}

router.beforeEach((_to, from) => {
  if (from.fullPath) {
    scrollPositions.set(from.fullPath, window.scrollY)
  }
  return true
})

router.afterEach((to) => {
  const token = ++restoreToken
  if (cancelRestore) cancelRestore()
  const target = scrollPositions.get(to.fullPath) ?? 0

  let cancelled = false
  const cancel = () => {
    cancelled = true
  }
  const cleanup = () => {
    window.removeEventListener('wheel', cancel)
    window.removeEventListener('touchstart', cancel)
    window.removeEventListener('keydown', cancel)
    window.removeEventListener('pointerdown', cancel)
  }
  cancelRestore = () => {
    cancelled = true
    cleanup()
  }
  // 用户一旦主动滚动/按键/点击，就停止恢复，避免和用户抢滚动条
  window.addEventListener('wheel', cancel, { passive: true })
  window.addEventListener('touchstart', cancel, { passive: true })
  window.addEventListener('keydown', cancel)
  window.addEventListener('pointerdown', cancel, { passive: true })

  let attempts = 0
  const apply = () => {
    if (cancelled || token !== restoreToken) {
      cleanup()
      return
    }
    window.scrollTo({ top: target, left: 0, behavior: 'auto' })
    attempts += 1
    // 页面数据是异步加载的，高度可能一开始不够；最多重试 1 秒
    if (attempts < 10 && Math.abs(window.scrollY - target) > 2) {
      window.setTimeout(apply, 100)
    } else {
      cleanup()
    }
  }
  requestAnimationFrame(() => requestAnimationFrame(apply))
})

// 刷新令牌失败（含被远程下线）时统一回登录页
onUnauthorized(() => {
  const auth = useAuthStore()
  auth.forget()
  void router.replace({ name: 'login', query: { expired: '1' } })
})

export default router