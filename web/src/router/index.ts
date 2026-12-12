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

// 刷新令牌失败（含被远程下线）时统一回登录页
onUnauthorized(() => {
  const auth = useAuthStore()
  auth.forget()
  void router.replace({ name: 'login', query: { expired: '1' } })
})

export default router