import { createRouter, createWebHistory } from 'vue-router'
import { useUserStore } from '@/stores/user'

const routes = [
  // ==================== C 端 ====================
  {
    path: '/',
    name: 'ClientLayout',
    component: () => import('@/views/client/Layout.vue'),
    children: [
      { path: '', redirect: '/sessions' },
      { path: 'sessions', name: 'SessionList', component: () => import('@/views/client/SessionList.vue'), meta: { title: '场次列表' } },
      { path: 'sessions/:id', name: 'SessionDetail', component: () => import('@/views/client/SessionDetail.vue'), meta: { title: '场次详情' } },
      { path: 'reservations', name: 'MyReservations', component: () => import('@/views/client/MyReservations.vue'), meta: { title: '我的预约', requiresAuth: true } },
      { path: 'ai-chat', name: 'AiChat', component: () => import('@/views/client/AiChat.vue'), meta: { title: 'AI 客服' } }
    ]
  },
  // ==================== B 端 ====================
  {
    path: '/admin',
    name: 'AdminLayout',
    component: () => import('@/views/admin/Layout.vue'),
    meta: { requiresAuth: true, requiresAdmin: true },
    children: [
      { path: '', redirect: '/admin/dashboard' },
      { path: 'dashboard', name: 'Dashboard', component: () => import('@/views/admin/Dashboard.vue'), meta: { title: '数据看板' } },
      { path: 'sessions', name: 'AdminSessions', component: () => import('@/views/admin/SessionManage.vue'), meta: { title: '场次管理' } },
      { path: 'documents', name: 'AdminDocuments', component: () => import('@/views/admin/DocumentManage.vue'), meta: { title: '文档管理' } }
    ]
  },
  { path: '/login', name: 'Login', component: () => import('@/views/Login.vue'), meta: { title: '登录' } },
  { path: '/:pathMatch(.*)*', redirect: '/' }
]

const router = createRouter({
  history: createWebHistory(),
  routes,
  scrollBehavior() {
    return { top: 0 }
  }
})

// 路由守卫
router.beforeEach((to, from, next) => {
  const userStore = useUserStore()
  document.title = to.meta.title ? `${to.meta.title} - 智预约` : '智预约'

  if (to.meta.requiresAuth && !userStore.token) {
    next('/login?redirect=' + encodeURIComponent(to.fullPath))
    return
  }
  // ⚠️ 后端 role 是数字码（1~4），不是字符串 'admin'，必须用 store 的 isAdmin 判断
  if (to.meta.requiresAdmin && !userStore.isAdmin) {
    next('/')
    return
  }
  next()
})

export default router
