import { createRouter, createWebHashHistory } from 'vue-router'
import { onUnauthorized } from '@glean/shared/api/http'
import { useAuthStore } from '@glean/shared/stores/auth'
import { clearNativeSync } from '@/native/gleanNative'

const router = createRouter({
  // Capacitor 离线本地资源加载使用 Hash 路由最稳妥
  history: createWebHashHistory(),
  routes: [
    {
      path: '/login',
      name: 'login',
      component: () => import('@/views/LoginView.vue'),
      meta: { public: true, title: '登录' },
    },
    {
      path: '/',
      component: () => import('@/layouts/MobileShell.vue'),
      children: [
        { path: '', redirect: '/inbox' },
        {
          path: 'inbox',
          name: 'inbox',
          component: () => import('@/views/InboxView.vue'),
          meta: { title: '收件箱' },
        },
        {
          path: 'schedule',
          name: 'schedule',
          component: () => import('@/views/ScheduleView.vue'),
          meta: { title: '日程' },
        },
        {
          path: 'ingest',
          name: 'ingest',
          component: () => import('@/views/IngestView.vue'),
          meta: { title: '投递' },
        },
        {
          path: 'me',
          name: 'me',
          component: () => import('@/views/MeView.vue'),
          meta: { title: '我的' },
        },
      ],
    },
    { path: '/:pathMatch(.*)*', redirect: '/inbox' },
  ],
})

router.beforeEach((to) => {
  const auth = useAuthStore()
  if (!to.meta.public && !auth.signedIn) {
    return { name: 'login', query: to.fullPath === '/' ? {} : { redirect: to.fullPath } }
  }
  if (to.name === 'login' && auth.signedIn) {
    return { path: '/inbox' }
  }
  return true
})

onUnauthorized(() => {
  const auth = useAuthStore()
  auth.forget()
  void clearNativeSync()
  void router.replace({ name: 'login', query: { expired: '1' } })
})

export default router
