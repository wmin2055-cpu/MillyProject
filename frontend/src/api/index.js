import axios from 'axios'
import { ElMessage } from 'element-plus'

const http = axios.create({ baseURL: '/api', timeout: 20000 })

/**
 * 401 统一出口：由 router 注册，跳登录页。
 * 让 api 层不直接依赖 router，避免循环引用。
 */
let unauthorizedHandler = null
export function setUnauthorizedHandler(fn) { unauthorizedHandler = fn }

http.interceptors.response.use(
  r => r.data,
  e => {
    const cfg = e.config || {}
    const status = e.response?.status
    const data = e.response?.data || {}
    const silent = cfg.silent === true

    if (status === 401) {
      if (cfg.url !== '/auth/login') {
        if (!silent) ElMessage.warning('登录已失效，请重新登录')
        unauthorizedHandler?.()
      }
    } else if (!silent) {
      // 错误响应统一结构见技术方案 9：{code, message, errors?, traceId?}
      if (Array.isArray(data.errors) && data.errors.length) {
        ElMessage.error(data.errors.join('；'))
      } else if (status === 403) {
        ElMessage.error(data.message || '无权执行此操作')
      } else if (status === 409) {
        ElMessage.error(data.message || '当前状态不允许该操作')
      } else if (status === 423) {
        ElMessage.error(data.message || '账号已锁定，请稍后再试')
      } else {
        ElMessage.error(data.message || e.message || '请求失败')
      }
    }
    return Promise.reject(e)
  }
)

export const api = {
  // ---------- 登录鉴权（方案 9.1） ----------
  login: (username, password) => http.post('/auth/login', { username, password }),
  logout: () => http.post('/auth/logout'),
  me: (opts = {}) => http.get('/auth/me', opts),

  // 模板
  listTemplates: () => http.get('/templates'),
  getTemplate: id => http.get(`/templates/${id}`),
  saveTemplate: body => http.post('/templates', body),

  // 批次（P1）
  listCampaigns: params => http.get('/campaigns', { params }),
  getCampaign: (batchNo, opts = {}) => http.get(`/campaigns/${batchNo}`, opts),
  deleteCampaign: batchNo => http.delete(`/campaigns/${batchNo}`),
  reuseCampaign: batchNo => http.get(`/campaigns/${batchNo}/reuse`),

  // 群发（P4）
  estimate: body => http.post('/campaigns/estimate', body),
  createCampaign: body => http.post('/campaigns', body),

  // 发送控制（方案 9.2）
  pauseCampaign: batchNo => http.post(`/campaigns/${batchNo}/pause`),
  resumeCampaign: batchNo => http.post(`/campaigns/${batchNo}/resume`),
  cancelCampaign: batchNo => http.post(`/campaigns/${batchNo}/cancel`),
  retryFailed: batchNo => http.post(`/campaigns/${batchNo}/retry-failed`),
  /** 重新构建收件人集合（F-6：构建失败时的自救入口，后端 B-4 提供） */
  rebuildCampaign: batchNo => http.post(`/campaigns/${batchNo}/rebuild`),

  // 进度与明细（方案 9.3）
  campaignProgress: (batchNo, opts = {}) => http.get(`/campaigns/${batchNo}/progress`, { silent: true, ...opts }),
  listRecipients: (batchNo, params) => http.get(`/campaigns/${batchNo}/recipients`, { params, silent: true }),

  // 分类（P3）
  listSegments: () => http.get('/segments'),
  segmentStats: () => http.get('/segments/stats'),
  listSegmentsManage: () => http.get('/segments/manage'),
  saveSegments: items => http.post('/segments/manage', items),
  resetSegments: () => http.post('/segments/manage/reset'),

  // 单人搜索（P4）
  pickUsers: kw => http.get('/users/pick', { params: { kw } }),

  // 预览（P2）
  preview: blocks => http.post('/mail/preview', blocks),

  /**
   * 上传邮件素材图片（图文模块用）。
   * 走 multipart，返回 { url, contentType, size }；url 是相对路径 /api/assets/...
   * 单独设 timeout：5MB 图片在慢网络下 20s 可能不够。
   */
  uploadAsset: file => {
    const fd = new FormData()
    fd.append('file', file)
    return http.post('/assets', fd, { timeout: 60000 })
  },

  // 健康（含 mailMode：real / simulated）
  health: (opts = {}) => http.get('/health', { silent: true, ...opts })
}

export default http