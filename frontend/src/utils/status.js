/**
 * 批次状态口径（技术方案 4 / 需求 M3 状态机）。
 *
 * 后端 7 个合法状态：draft / scheduled / sending / paused / sent / partial / failed
 * 另有 cancelled（取消）、simulated 由 mode 字段单独表达，不混进 status。
 *
 * 页面标签沿用一期映射（M3-AC4 要求"沿用一期方案 4.4"）：
 *   sent、partial 都显示"已发送"，但 partial 的失败数必须标红可见（M5-AC5）
 */

export const UI_STATUS = {
  draft: '草稿',
  scheduled: '定时待发送',
  sending: '发送中',
  paused: '发送中',
  sent: '已发送',
  partial: '已发送',
  failed: '发送失败',
  cancelled: '已取消'
}

/** 列表筛选用的中文选项（与后端 mapStatusToDb 对应） */
export const STATUS_OPTIONS = ['全部', '已发送', '发送中', '定时待发送', '发送失败']

export function uiStatus(s) {
  return UI_STATUS[s] || s || '—'
}

/** 发送中但暂停时，标签仍为"发送中"，需要额外的副标提示 */
export function isPaused(s) {
  return s === 'paused'
}

export function isRunning(s) {
  return s === 'sending' || s === 'paused' || s === 'scheduled'
}

/** 有失败明细时的强调样式：partial 也要标红失败数 */
export function isPartial(s) {
  return s === 'partial'
}

/** 明细状态（mail_recipient.status） */
export const RECIPIENT_STATUS = {
  pending: '待发送',
  sending: '发送中',
  sent: '已提交',
  bounced: '退信',
  complained: '投诉',
  failed: '失败',
  dead: '失败',
  cancelled: '已取消'
}

export function recipientStatusLabel(s) {
  return RECIPIENT_STATUS[s] || s || '—'
}

/**
 * 明细筛选下拉：全部 / 成功 / 失败 / 进行中 / 退信
 *
 * 「全部」用 'all' 而不是 ''：Element Plus 把空字符串当成"未选择"，会显示占位符
 * 「请选择」，看起来像没选过筛选条件（界面设计 §5 要求默认显示「全部」）。
 */
export const RECIPIENT_FILTERS = [
  { value: 'all', label: '全部' },
  { value: 'sent', label: '成功' },
  { value: 'failed', label: '失败' },
  { value: 'pending', label: '进行中' },
  { value: 'bounced', label: '退信' }
]

/**
 * 成功率口径（M8-AC2 / M8-AC4）。
 *
 * 未接入服务商回执时只能叫"提交成功率"（成功 = 服务商已接受）；
 * 只有 detail.hasDeliveryReceipt 为真时才叫"送达率"。
 * 两个口径不允许混用一个标签。
 */
export function rateLabel(hasReceipt) {
  return hasReceipt ? '送达率' : '提交成功率'
}

export function rateValue(okCnt, total) {
  if (!total) return 0
  return Math.round((okCnt * 10000) / total) / 100
}

/** 发送模式：mode=simulated 时界面必须显式提示（技术方案 3.4） */
export function isSimulated(mode) {
  return mode === 'simulated'
}

export function modeLabel(mode) {
  return mode === 'real' ? '真实投递' : '模拟发送'
}