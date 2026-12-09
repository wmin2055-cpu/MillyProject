import { createRouter, createWebHashHistory } from 'vue-router'
import pinia from '../stores'
import { useAuthStore } from '../stores/auth'

/**
 * 路由（M1-AC1：未登录访问任意业务页跳登录页，URL 不残留业务页）。
 *
 * meta.public = true 的页面不需要登录（只有登录页）。
 * meta.perm   = 需要的权限码，无权限时跳 403 页而不是白屏。
 */
const routes = [
  { path: '/', redirect: '/campaigns' },
  {
    path: '/login',
    name: 'login',
    component: () => import('../views/Login.vue'),
    meta: { title: '登录', public: true }
  },
  {
    path: '/campaigns',
    name: 'campaign-list',
    component: () => import('../views/CampaignList.vue'),
    meta: { title: '推广邮件列表', perm: 'campaign:read' }
  },
  {
    path: '/editor/:id?',
    name: 'template-editor',
    component: () => import('../views/TemplateEditor.vue'),
    meta: { title: '邮件模板编排', perm: 'template:write' }
  },
  {
    path: '/target/:batchNo?',
    name: 'campaign-target',
    component: () => import('../views/CampaignTarget.vue'),
    meta: { title: '群发用户选择', perm: 'campaign:send' }
  },
  {
    path: '/detail/:batchNo',
    name: 'campaign-detail',
    component: () => import('../views/CampaignDetail.vue'),
    meta: { title: '发送详情', perm: 'campaign:read' }
  },
  {
    path: '/segments',
    name: 'segment-manage',
    component: () => import('../views/SegmentManage.vue'),
    meta: { title: '用户分类管理', perm: 'segment:read' }
  },
  {
    path: '/403',
    name: 'forbidden',
    component: () => import('../views/Forbidden.vue'),
    meta: { title: '无访问权限' }
  },
  { path: '/:pathMatch(.*)*', redirect: '/campaigns' }
]

const router = createRouter({
  history: createWebHashHistory(),
  routes
})

router.beforeEach(async to => {
  const auth = useAuthStore(pinia)

  // 首次进入：向服务端确认登录态（Cookie 是 HttpOnly，前端无法自行判断）
  if (!auth.checked) {
    await auth.fetchMe()
  }

  if (to.meta.public) {
    // 已登录还去登录页 → 回列表
    if (auth.isLoggedIn && to.name === 'login') return { path: '/campaigns' }
    return true
  }

  if (!auth.isLoggedIn) {
    // M1-AC1 要求登录页 URL 不残留业务页，来源路径走 sessionStorage 而非 query
    try {
      if (to.fullPath && to.fullPath !== '/' && to.fullPath !== '/campaigns') {
        sessionStorage.setItem('mailops_after_login', to.fullPath)
      }
    } catch (e) { /* 隐私模式禁用 storage 时忽略 */ }
    return { name: 'login' }
  }

  if (to.meta.perm && !auth.can(to.meta.perm)) {
    return { name: 'forbidden', query: { from: to.fullPath } }
  }

  return true
})

router.afterEach(to => {
  document.title = to.meta.title ? `${to.meta.title} · Milly 运营后台` : 'Milly 运营后台'
})

export default router
