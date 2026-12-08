import { createRouter, createWebHashHistory } from 'vue-router'

const routes = [
  { path: '/', redirect: '/campaigns' },
  {
    path: '/campaigns',
    name: 'campaign-list',
    component: () => import('../views/CampaignList.vue'),
    meta: { title: '推广邮件列表' }
  },
  {
    path: '/editor/:id?',
    name: 'template-editor',
    component: () => import('../views/TemplateEditor.vue'),
    meta: { title: '邮件模板编排' }
  },
  {
    path: '/target/:batchNo?',
    name: 'campaign-target',
    component: () => import('../views/CampaignTarget.vue'),
    meta: { title: '群发用户选择' }
  },
  {
    path: '/detail/:batchNo',
    name: 'campaign-detail',
    component: () => import('../views/CampaignDetail.vue'),
    meta: { title: '发送详情' }
  },
  {
    path: '/segments',
    name: 'segment-manage',
    component: () => import('../views/SegmentManage.vue'),
    meta: { title: '用户分类管理' }
  }
]

export default createRouter({
  history: createWebHashHistory(),
  routes
})