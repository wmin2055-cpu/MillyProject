import axios from 'axios'
import { ElMessage } from 'element-plus'

const http = axios.create({ baseURL: '/api', timeout: 20000 })

http.interceptors.response.use(
  r => r.data,
  e => {
    const msg = e.response?.data?.message || e.message || '请求失败'
    ElMessage.error(msg)
    return Promise.reject(e)
  }
)

export const api = {
  // 模板
  listTemplates: () => http.get('/templates'),
  getTemplate: id => http.get(`/templates/${id}`),
  saveTemplate: body => http.post('/templates', body),

  // 批次（P1）
  listCampaigns: params => http.get('/campaigns', { params }),
  getCampaign: batchNo => http.get(`/campaigns/${batchNo}`),
  deleteCampaign: batchNo => http.delete(`/campaigns/${batchNo}`),
  reuseCampaign: batchNo => http.get(`/campaigns/${batchNo}/reuse`),

  // 群发（P4）
  estimate: body => http.post('/campaigns/estimate', body),
  createCampaign: body => http.post('/campaigns', body),

  // 分类（P3）
  listSegments: () => http.get('/segments'),
  listSegmentsManage: () => http.get('/segments/manage'),
  saveSegments: items => http.post('/segments/manage', items),
  resetSegments: () => http.post('/segments/manage/reset'),

  // 单人搜索（P4）
  pickUsers: kw => http.get('/users/pick', { params: { kw } }),

  // 预览（P2）
  preview: blocks => http.post('/mail/preview', blocks),

  // 健康
  health: () => http.get('/health')
}

export default http