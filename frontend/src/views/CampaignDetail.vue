<template>
  <div v-loading="loading">
    <!-- 加载失败：批次不存在 / 被删除 / 服务异常，不能白屏（异步必须给失败态） -->
    <div v-if="loadError" class="page-card load-fail">
      <el-icon class="fail-icon"><WarningFilled /></el-icon>
      <div class="fail-title">{{ loadError.title }}</div>
      <div class="fail-desc">{{ loadError.desc }}</div>
      <div v-if="loadError.traceId" class="fail-trace">追踪号：{{ loadError.traceId }}</div>
      <div class="fail-actions">
        <el-button @click="loadPage">重试</el-button>
        <el-button type="primary" @click="$router.push('/campaigns')">返回批次列表</el-button>
      </div>
    </div>

    <div v-else>
    <!-- 模拟发送模式：必须显眼，不能让用户以为真发了（技术方案 3.4 / 任务硬要求 4） -->
    <div v-if="simulated" class="sim-banner">
      <div class="sim-banner-main">
        <el-icon class="sim-icon"><WarningFilled /></el-icon>
        <div>
          <div class="sim-title">当前为模拟发送，未真实投递</div>
          <div class="sim-desc">
            后端未配置真实邮件服务商，本批邮件<b>没有真的发出</b>，下方数字只是模拟结果，
            不能当作送达数据对外汇报。
          </div>
        </div>
      </div>
      <div v-if="mailConfigError" class="sim-reason">原因：{{ mailConfigError }}</div>
    </div>

    <div class="page-card" style="margin-bottom:14px;display:flex;align-items:center;gap:12px;flex-wrap:wrap">
      <el-button link @click="$router.push('/campaigns')">
        <el-icon><ArrowLeft /></el-icon> 返回列表
      </el-button>
      <span style="font-size:17px;font-weight:600">发送详情</span>
      <span style="color:#8b9bb0;font-size:12.5px">{{ campaign.batch_no }}</span>
      <span class="status-tag" :class="statusTagClass">{{ statusText }}</span>
      <span v-if="isPaused(campaign.status)" class="paused-tag">已暂停</span>
      <span v-if="campaign.mode" class="mode-tag" :class="campaign.mode === 'real' ? 'mode-real' : 'mode-sim'">
        {{ modeLabel(campaign.mode) }}
      </span>
      <div style="flex:1"></div>

      <!-- 发送控制：按权限 + 状态渲染，不渲染非法操作（M3-AC5） -->
      <el-button v-if="canPause" size="small" :loading="acting" @click="act('pause')">暂停</el-button>
      <el-button v-if="canResume" size="small" type="primary" :loading="acting" @click="act('resume')">恢复</el-button>
      <el-button v-if="canCancel" size="small" :loading="acting" @click="act('cancel')">取消批次</el-button>
      <el-button v-if="canRetry" size="small" type="warning" :loading="acting" @click="retryFailed">
        重试失败项
      </el-button>
      <!-- F-6：构建失败/未构建时的自救入口（后端 B-4 rebuild；仅运营/管理员可见） -->
      <el-button v-if="canRebuild" size="small" type="primary" plain :loading="acting" @click="rebuild">
        重新构建
      </el-button>
      <el-button size="small" @click="refresh" :loading="refreshing">
        <el-icon style="margin-right:3px"><Refresh /></el-icon>刷新
      </el-button>
    </div>

    <!-- 基础信息 -->
    <div class="page-card" style="margin-bottom:14px">
      <div class="sec-head">基础信息</div>
      <div class="info-grid">
        <div class="info-item"><span>邮件名称</span><b>{{ campaign.name || '—' }}</b></div>
        <div class="info-item"><span>批次号</span><b>{{ campaign.batch_no }}</b></div>
        <div class="info-item"><span>邮件类型</span>
          <b><span class="type-tag" :class="'t-' + campaign.type">{{ campaign.type }}</span></b>
        </div>
        <div class="info-item"><span>邮件主题</span><b>{{ campaign.subject || '—' }}</b></div>
        <div class="info-item"><span>发件人</span><b>{{ campaign.sender || '—' }}</b></div>
        <div class="info-item"><span>发送时间</span><b>{{ campaign.send_time || '—' }}</b></div>
        <div class="info-item"><span>开始 / 结束</span>
          <b>{{ fmtTime(campaign.started_at) }} → {{ fmtTime(campaign.finished_at) || '进行中' }}</b>
        </div>
        <div class="info-item"><span>发送速率</span><b>{{ campaign.rate_per_hour || 0 }} 封 / 小时</b></div>
      </div>
    </div>

    <!-- 进度与成败数（M8） -->
    <div class="page-card" style="margin-bottom:14px">
      <div class="sec-head">
        发送进度
        <span v-if="polling" class="live-hint">
          <span class="live-dot"></span>每 10 秒自动刷新
        </span>
        <div style="flex:1"></div>
        <span class="rate-note">{{ rateHint }}</span>
      </div>

      <el-progress :percentage="progressPct" :stroke-width="14" :status="progressStatus" style="margin-bottom:16px">
        <span class="progress-inner">{{ progressPct }}%</span>
      </el-progress>

      <div class="stat-row">
        <div class="stat-card">
          <div class="stat-num">{{ fmt(stats.total) }}</div>
          <div class="stat-lbl">收件人总数</div>
        </div>
        <div class="stat-card">
          <div class="stat-num" style="color:#34a853">{{ fmt(stats.ok) }}</div>
          <div class="stat-lbl">提交成功</div>
        </div>
        <div class="stat-card" :class="{ 'stat-clickable': stats.fail > 0 }"
             :title="stats.fail > 0 ? '点击查看失败明细' : ''"
             @click="jumpToFailed">
          <div class="stat-num" :style="stats.fail ? 'color:#f04438' : 'color:#8b9bb0'">{{ fmt(stats.fail) }}</div>
          <div class="stat-lbl">失败<span v-if="stats.fail > 0" class="stat-more">查看明细 ›</span></div>
        </div>
        <div class="stat-card">
          <div class="stat-num" style="color:#2f7cf6">{{ fmt(stats.inflight) }}</div>
          <div class="stat-lbl">进行中</div>
        </div>
        <div class="stat-card">
          <div class="stat-num" style="color:#f79009">{{ rate }}%</div>
          <div class="stat-lbl">{{ rateName }}</div>
        </div>
      </div>

      <div v-if="hasReceipt" class="stat-row" style="margin-top:12px;margin-bottom:0">
        <div class="stat-card"><div class="stat-num">{{ fmt(stats.delivered) }}</div><div class="stat-lbl">送达</div></div>
        <div class="stat-card"><div class="stat-num">{{ fmt(stats.bounced) }}</div><div class="stat-lbl">退信</div></div>
        <div class="stat-card"><div class="stat-num">{{ fmt(stats.complained) }}</div><div class="stat-lbl">投诉</div></div>
        <div class="stat-card"><div class="stat-num">{{ fmt(stats.unsubscribed) }}</div><div class="stat-lbl">退订</div></div>
      </div>

      <el-alert v-if="buildStatus === 'building'" type="info" :closable="false" style="margin-top:14px">
        收件人构建中（已完成 {{ fmt(stats.total) }} 条），构建完成后总数才会是终值。
        构建超过 10 分钟未完成时后端会自动重建；若反复失败会置为「构建失败」，届时可点上方「重新构建」手动重试。
      </el-alert>

      <!-- F-6：构建失败必须显式告知并提供自救入口，不能只显示一行 0 -->
      <el-alert v-if="buildStatus === 'failed'" type="error" :closable="false" style="margin-top:14px">
        <template #title>
          收件人构建失败，该批次当前无法发送
          <span v-if="buildError" class="build-err">原因：{{ buildError }}</span>
          <el-button v-if="canRebuild" link type="primary" size="small"
                     style="margin-left:8px" @click="rebuild">重新构建</el-button>
        </template>
      </el-alert>
    </div>

    <!-- 失败原因分布（M8 失败原因分布 + S3 明细） -->
    <div v-if="errorBreakdown.length" class="page-card" style="margin-bottom:14px">
      <div class="sec-head">
        失败原因分布
        <span class="hint">共 {{ fmt(stats.fail) }} 条失败</span>
      </div>
      <div class="err-list">
        <div v-for="e in errorBreakdown" :key="e.code" class="err-item">
          <div class="err-code">{{ e.code || '未知错误' }}</div>
          <div class="err-bar">
            <div class="err-bar-inner" :style="{ width: e.barPct + '%' }"></div>
          </div>
          <div class="err-cnt">{{ fmt(e.count) }}<span class="err-pct">（{{ e.pct }}%）</span></div>
        </div>
      </div>
      <div class="err-tip">
        点下方"失败"筛选可逐条查看失败收件人与原始错误信息；已重试到上限的行需要人工判断，
        可点右上"重试失败项"再投一次（只重投失败行，不重复发送成功行）。
      </div>
    </div>

    <div class="detail-grid">
      <!-- 明细表 -->
      <div class="page-card">
        <div class="sec-head">
          收件人明细
          <div style="flex:1"></div>
          <el-select v-model="rcp.filter" size="small" style="width:120px" @change="reloadRecipients">
            <el-option v-for="f in RECIPIENT_FILTERS" :key="f.value" :label="f.label" :value="f.value" />
          </el-select>
        </div>

        <el-alert v-if="rcp.error" type="error" :closable="false" style="margin-bottom:10px">
          <template #title>
            {{ rcp.error }}
            <el-button link type="primary" size="small" style="margin-left:8px"
                       @click="loadRecipients">重试</el-button>
          </template>
        </el-alert>

        <el-table :data="rcp.rows" v-loading="rcp.loading" size="small"
                  :header-cell-style="{background:'#f7f9fc'}" style="width:100%">
          <!-- F-7：空态按界面设计 2.4 / 5.4 区分，不再一律「暂无数据」 -->
          <template #empty>
            <div class="tbl-empty">
              <el-empty :image-size="60" :description="emptyState.text">
                <el-button v-if="emptyState.action" link type="primary" @click="emptyState.onAction">
                  {{ emptyState.action }}
                </el-button>
              </el-empty>
            </div>
          </template>
          <el-table-column prop="email" label="收件人" min-width="180" show-overflow-tooltip />
          <el-table-column label="状态" width="96">
            <template #default="{ row }">
              <span :class="['rcp-tag', 'r-' + row.status]">{{ recipientStatusLabel(row.status) }}</span>
            </template>
          </el-table-column>
          <el-table-column label="尝试" width="62" align="center">
            <template #default="{ row }">{{ row.attempts ?? 0 }}</template>
          </el-table-column>
          <el-table-column label="错误码 / 原因" min-width="220">
            <template #default="{ row }">
              <div v-if="row.errorCode || row.errorMsg">
                <span class="err-code-text">{{ row.errorCode || '—' }}</span>
                <span class="err-msg-text">{{ row.errorMsg || '' }}</span>
              </div>
              <span v-else style="color:#b0bccd">—</span>
            </template>
          </el-table-column>
          <el-table-column label="发送时间" width="132">
            <template #default="{ row }">{{ fmtTime(row.sentAt, true) || '—' }}</template>
          </el-table-column>
        </el-table>

        <div class="pager">
          <span style="color:#6b7a90;font-size:13px">共 {{ fmt(rcp.total) }} 条</span>
          <el-pagination background layout="prev, pager, next" :total="rcp.total"
                         :page-size="rcp.size" v-model:current-page="rcp.page" @change="loadRecipients" />
        </div>

        <div class="mask-note">
          <el-icon><InfoFilled /></el-icon>
          邮箱按脱敏方式展示（如 a***@example.com），完整地址不落到浏览器。
        </div>
      </div>

      <!-- 右列：配置 + 邮件内容 -->
      <div>
        <div class="page-card" style="margin-bottom:14px">
          <div class="sec-head"><el-icon><User /></el-icon> 群发配置</div>
          <div class="recv-list">
            <div class="recv-row"><span>目标分类</span><b>{{ segNames }}</b></div>
            <div class="recv-row"><span>单独添加</span><b>{{ pickedList.length ? pickedList.length + ' 人' : '无' }}</b></div>
            <div class="recv-row"><span>排除规则</span><b>{{ excludeText }}</b></div>
            <div class="recv-row"><span>优先级</span><b>{{ campaign.priority === 'high' ? '高优先级' : '普通' }}</b></div>
            <div class="recv-row"><span>发送方式</span><b>
              <template v-if="campaign.schedule_type === 'scheduled'">
                定时发送
                <span class="sched-at">（计划 {{ campaign.send_time || '—' }}）</span>
                <span v-if="campaign.status === 'scheduled'" class="sched-at">· 到点自动开始，开始前可取消</span>
              </template>
              <template v-else>立即发送</template>
            </b></div>
          </div>

          <div v-if="pickedList.length" class="picked-list">
            <div class="pk-title">单独添加的收件人</div>
            <div v-for="u in pickedList" :key="u.id" class="pk-item">
              <span style="font-weight:600">{{ u.nick }}</span>
              <span style="color:#8b9bb0;font-size:12.5px">{{ u.email }}</span>
            </div>
          </div>

          <div style="margin-top:16px">
            <el-button v-if="auth.can('campaign:send')" style="width:100%" @click="resend">
              基于此配置再次群发
            </el-button>
          </div>
        </div>

        <div class="page-card">
          <div class="sec-head"><el-icon><Message /></el-icon> 邮件内容</div>
          <div class="email-frame">
            <div class="preview-subject">Subject：{{ campaign.subject || '（无主题）' }}</div>
            <!-- F-1：预览沙箱。sandbox 最小权限（不含 allow-same-origin / allow-scripts），
                 渲染 HTML 里任何脚本都不执行，且与主站隔离为独立源 -->
            <iframe ref="iframeRef" style="height:520px" sandbox="" />
          </div>
        </div>
      </div>
    </div>
    </div>
  </div>
</template>

<script setup>
import { ref, computed, onMounted, onBeforeUnmount, nextTick, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { api } from '../api'
import { useAuthStore } from '../stores/auth'
import {
  uiStatus, isPaused, isRunning, modeLabel, recipientStatusLabel,
  RECIPIENT_FILTERS, rateLabel, rateValue
} from '../utils/status'
import { sanitizeRenderedHtml } from '../utils/sanitize'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()

const campaign = ref({})
const loading = ref(false)
const refreshing = ref(false)
const acting = ref(false)
const iframeRef = ref(null)
const polling = ref(false)

const simulated = ref(false)
const mailConfigError = ref('')
/** 加载失败态：批次不存在/已删除/服务异常时给出可操作提示，而不是空白页 */
const loadError = ref(null)

/** 进度数字（/progress 轻量接口，回退到批次详情字段） */
const stats = ref({ total: 0, ok: 0, fail: 0, inflight: 0, delivered: 0, bounced: 0, complained: 0, unsubscribed: 0 })
const buildStatus = ref('')
/** 构建失败原因（F-6：详情接口 last_error 字段） */
const buildError = ref('')

const rcp = ref({ rows: [], total: 0, page: 1, size: 50, filter: 'all', loading: false, error: '' })

/**
 * F-7 明细空态：按界面设计 2.4 / 5.4 区分四种情况，不再一律「暂无数据」。
 *
 * 1) 拉取失败 → 不能说"没有记录"，否则是在没数据的情况下下结论；
 * 2) 构建中 → 明细尚未生成（不是"真的没有"）；
 * 3) 批次确实没有收件人 → 该批次没有收件人明细；
 * 4) 筛选/翻页导致为空 → 按筛选区分：全批无失败 vs 当前筛选无记录 vs 翻页越界。
 */
const FAILED_FILTER_LABEL = { failed: '失败', sent: '提交成功', pending: '进行中', bounced: '退信' }

const emptyState = computed(() => {
  const total = rcp.value.total || 0
  const filter = rcp.value.filter
  const page = rcp.value.page || 1

  // 1) 拉取失败：给出重试入口，绝不下"没有记录"的结论
  if (rcp.value.error) {
    return { text: '明细加载失败，请点上方「重试」重新拉取', action: '', onAction: () => {} }
  }
  // 2) 构建中：明细尚未生成
  if (buildStatus.value === 'building') {
    return { text: '收件人明细尚未生成，构建完成后可查看', action: '', onAction: () => {} }
  }
  // 3) 翻页越界（本筛选有数据但当前页为空）
  if (total > 0 && page > 1) {
    return {
      text: `已经到底了，共 ${total.toLocaleString('zh-CN')} 条${FAILED_FILTER_LABEL[filter] || ''}记录，请回到第 1 页`,
      action: '回到第 1 页',
      onAction: () => { rcp.value.page = 1; loadRecipients() }
    }
  }
  // 4) 批次整体没有收件人
  const batchTotal = stats.value.total || 0
  if (!filter || filter === 'all') {
    return batchTotal === 0 && campaign.value.status !== 'sending'
      ? { text: '该批次没有收件人明细', action: '', onAction: () => {} }
      : { text: '暂无收件人明细', action: '', onAction: () => {} }
  }
  // 5) 按筛选区分：批次本来就没有失败（成功率 100%）≠ 当前筛选没记录
  if (filter === 'failed' && (stats.value.fail || 0) === 0) {
    return {
      text: '该批次没有失败记录（提交成功率 100%）',
      action: '切回全部',
      onAction: () => switchFilter('all')
    }
  }
  return {
    text: `暂无收件人明细：当前筛选条件下没有${FAILED_FILTER_LABEL[filter] || '匹配'}记录`,
    action: '切回全部',
    onAction: () => switchFilter('all')
  }
})
const errorBreakdown = ref([])

const fmt = n => (n ?? 0).toLocaleString('zh-CN')
function fmtTime(s, short) {
  if (!s) return ''
  // 后端可能给 ISO 或已格式化字符串
  const d = new Date(s)
  if (isNaN(d.getTime())) return String(s)
  const p = n => String(n).padStart(2, '0')
  const base = `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}`
  return short ? base.slice(5) : base
}

const progressPct = computed(() => {
  const t = stats.value.total || 0
  if (!t) return 0
  const done = (stats.value.ok || 0) + (stats.value.fail || 0)
  return Math.min(100, Math.round((done * 100) / t))
})
const progressStatus = computed(() => {
  if (campaign.value.status === 'failed') return 'exception'
  if (progressPct.value >= 100) return 'success'
  return ''
})

/**
 * 口径纪律（M8-AC2 / M8-AC4）：未接回执只能叫"提交成功率"。
 * 只有后端明确给出了回执口径字段时才切成"送达率"，同一批次只出现一个标签。
 */
const hasReceipt = computed(() => {
  const c = campaign.value
  return c.delivery_rate != null || c.delivered_cnt != null || c.hasDeliveryReceipt === true
})
const rateName = computed(() => rateLabel(hasReceipt.value))
/**
 * 模拟批次不能直接标"已发送"，否则运营会误以为真实发出。
 * 状态文案在 simulated 时改为"模拟完成"/"模拟失败"，颜色仍按原状态。
 */
const statusText = computed(() => {
  const s = campaign.value.status
  const base = uiStatus(s)
  if (!simulated.value) return base
  if (s === 'sent' || s === 'partial') return '模拟完成'
  if (s === 'failed') return '模拟失败'
  return base
})
const statusTagClass = computed(() => 's-' + uiStatus(campaign.value.status))
const rate = computed(() => {
  const c = campaign.value
  if (hasReceipt.value && c.delivery_rate != null) return round2(c.delivery_rate)
  if (c.submission_success_rate != null) return round2(c.submission_success_rate)
  return rateValue(stats.value.ok, stats.value.total)
})
const rateHint = computed(() =>
  hasReceipt.value
    ? '送达率 = 回执成功数 / 提交总数；退信与投诉单独计数，不计入成功'
    : '提交成功率 = 服务商已接受数 / 提交总数；未接入送达回执前不使用"送达率"口径'
)
function round2(n) {
  return Math.round(Number(n) * 100) / 100
}

const segNames = computed(() => {
  let ids = []
  try { ids = JSON.parse(campaign.value.segments || '[]') } catch { /* 保留空 */ }
  const defs = campaign.value.segment_defs || []
  if (!Array.isArray(ids) || !ids.length) return '仅单人添加'
  return ids.map(id => defs.find(d => d.id === id)?.name || id).join(' / ')
})
const pickedList = computed(() => {
  try {
    const v = JSON.parse(campaign.value.picked_users || '[]')
    return Array.isArray(v) ? v : []
  } catch { return [] }
})
const excludeText = computed(() => {
  let r = {}
  try { r = JSON.parse(campaign.value.exclude_rules || '{}') } catch { /* 保留空 */ }
  const on = []
  if (r.unsubscribed) on.push('已退订')
  if (r.recent7d) on.push('近7天已收')
  if (r.internal) on.push('内部账号')
  return on.length ? '排除 ' + on.join('、') : '不排除'
})

/** ---- 按钮渲染条件：前端不渲染非法/无权限操作（M1-AC4 / M3-AC5） ---- */
const canOperate = computed(() => auth.can('campaign:send'))
const canPause = computed(() => canOperate.value && campaign.value.status === 'sending')
const canResume = computed(() => canOperate.value && campaign.value.status === 'paused')
// 取消只对"定时未开始"与"已暂停"生效；发送中只能暂停
const canCancel = computed(() =>
  canOperate.value && ['scheduled', 'paused'].includes(campaign.value.status)
)
const canRetry = computed(() =>
  auth.can('batch:retry') && (stats.value.fail || 0) > 0 &&
  ['sent', 'partial', 'failed'].includes(campaign.value.status)
)
/**
 * F-6：重新构建入口。
 *
 * 只在「构建失败 / 未构建」且批次未终结时渲染（与后端 CampaignController#rebuild 的状态校验一致）：
 * build_status ∈ {failed, pending}，status ∉ {sent, partial, cancelled}。
 * 权限按后端 @RequirePermission({campaign:send})，只给运营/管理员，viewer 不渲染该按钮。
 * 两个额外排除：
 *   - building：后端对 building 返回 409，界面上不该出现点了必错的按钮；
 *   - scheduled + pending：定时批次是「等到了点才构建」，不是构建失败，重建会提前消耗一次性构建。
 */
const canRebuild = computed(() => {
  const s = campaign.value.status
  if (!canOperate.value || ['sent', 'partial', 'cancelled'].includes(s)) return false
  if (buildStatus.value === 'failed') return true
  return buildStatus.value === 'pending' && s !== 'scheduled'
})

function applyStats(src) {
  stats.value = {
    total: num(src.total),
    ok: num(src.ok_cnt ?? src.ok),
    fail: num(src.fail_cnt ?? src.fail),
    inflight: num(src.inflight_cnt ?? src.inflight),
    delivered: num(src.delivered_cnt ?? src.delivered),
    bounced: num(src.bounce_cnt ?? src.bounced),
    complained: num(src.complaint_cnt ?? src.complained),
    unsubscribed: num(src.unsubscribed_cnt ?? src.unsubscribed)
  }
}
const num = v => Number(v ?? 0) || 0

async function loadDetail() {
  loading.value = true
  try {
    const c = await api.getCampaign(route.params.batchNo)
    loadError.value = null
    campaign.value = c
    buildStatus.value = c.build_status || c.buildStatus || 'done'
    buildError.value = (buildStatus.value === 'failed' ? (c.last_error || '') : '')
    simulated.value = c.mode === 'simulated'
    applyStats(c)
    await nextTick()
    if (iframeRef.value) {
      // F-1：进 iframe 前先做前端协议白名单清洗（后端渲染层另有独立拦截，两侧都要有）
      iframeRef.value.srcdoc = sanitizeRenderedHtml(c.rendered_html ||
        '<body style="background:#170a1e;color:#8b7a99;font-family:sans-serif;padding:40px;text-align:center">该批次未保存渲染快照</body>').html
    }
  } catch (e) {
    loadError.value = describeLoadError(e)
  } finally {
    loading.value = false
  }
}

/** 把后端错误翻成运营能看懂、能行动的说明（不暴露堆栈） */
function describeLoadError(e) {
  const status = e?.response?.status
  const data = e?.response?.data || {}
  const batchNo = route.params.batchNo
  if (status === 404) {
    return {
      title: '批次不存在',
      desc: `批次 ${batchNo} 可能已被删除，或批次号有误。请回到列表重新选择。`
    }
  }
  if (status === 403) {
    return { title: '无权限查看该批次', desc: '当前账号没有「批次查看」权限，请联系管理员。' }
  }
  if (status === 401) {
    return { title: '登录已失效', desc: '请重新登录后再打开该批次。' }
  }
  return {
    title: '批次详情加载失败',
    desc: data.message || '服务暂时不可用，请稍后重试；若持续失败请联系管理员并提供追踪号。',
    traceId: data.traceId
  }
}

/** 发送模式优先取批次字段，其次取健康检查（健康检查失败不阻塞详情展示） */
async function loadHealth() {
  if (campaign.value.mode) {
    simulated.value = campaign.value.mode === 'simulated'
    return
  }
  try {
    const h = await api.health()
    simulated.value = (h.mailMode || h.mode) === 'simulated'
    mailConfigError.value = h.mailConfigError || ''
  } catch (e) { /* 健康检查拿不到就不显示横幅，不影响主流程 */ }
}

/** 页面级重载：同时恢复失败态、重新拉详情与明细 */
async function loadPage() {
  loadError.value = null
  await loadDetail()
  if (loadError.value) return
  await loadHealth()
  await loadRecipients()
  if (isRunning(campaign.value.status) && campaign.value.status !== 'scheduled') {
    startPolling()
  }
}

/** 轻量轮询：只读计数器（实测 0–1ms），不聚合明细（方案 9.3） */
async function pollProgress() {
  try {
    const p = await api.campaignProgress(route.params.batchNo)
    applyStats(p)
    if (p.status && p.status !== campaign.value.status) {
      campaign.value = { ...campaign.value, status: p.status }
    }
    if (p.finished) {
      await refreshOnce()
      await loadRecipients()
      stopPolling()
    }
  } catch (e) {
    // /progress 不可用时退化为拉整条批次详情来推进数值，不弹错、不停轮询
    await refreshOnce()
    if (!isRunning(campaign.value.status)) {
      await loadRecipients()
      stopPolling()
    }
  }
}

async function refreshOnce() {
  try {
    const c = await api.getCampaign(route.params.batchNo)
    campaign.value = c
    buildStatus.value = c.build_status || c.buildStatus || 'done'
    buildError.value = (buildStatus.value === 'failed' ? (c.last_error || '') : '')
    simulated.value = c.mode === 'simulated'
    applyStats(c)
  } catch (e) { /* 忽略 */ }
}

let timer = null
/** 页面隐藏时暂停轮询，避免后台空转（交付说明第五节约定）；回到前台自动恢复 */
function onVisibility() {
  if (document.hidden) {
    stopPolling()
  } else if (isRunning(campaign.value.status) && campaign.value.status !== 'scheduled' && !loadError.value) {
    startPolling()
  }
}
function startPolling() {
  if (timer) return
  polling.value = true
  timer = setInterval(async () => {
    if (!isRunning(campaign.value.status) && progressPct.value >= 100) {
      stopPolling()
      return
    }
    await pollProgress()
  }, 10000)
}
function stopPolling() {
  if (timer) { clearInterval(timer); timer = null }
  polling.value = false
}
document.addEventListener('visibilitychange', onVisibility)
onBeforeUnmount(() => {
  stopPolling()
  document.removeEventListener('visibilitychange', onVisibility)
})

async function refresh() {
  refreshing.value = true
  try {
    await loadDetail()
    await loadRecipients()
    ElMessage.success('已刷新')
  } finally { refreshing.value = false }
}

/** 明细分页 50 条/页（S3）；errorBreakdown 只在第一页返回 */
async function loadRecipients() {
  rcp.value.loading = true
  rcp.value.error = ''
  try {
    const params = { page: rcp.value.page, size: rcp.value.size }
    if (rcp.value.filter && rcp.value.filter !== 'all') params.status = rcp.value.filter
    const r = await api.listRecipients(route.params.batchNo, params)
    rcp.value.rows = r.rows || []
    rcp.value.total = r.total || 0

    if (r.errorBreakdown) {
      errorBreakdown.value = buildBreakdown(r.errorBreakdown)
    } else if (rcp.value.filter === 'all') {
      // 分页翻页时后端可能只在 page=1 返回分布；此处保留已有数据不覆盖
    }
  } catch (e) {
    // 明细拉取失败不白屏、不清空页面：给出中文提示 + 重试入口
    rcp.value.rows = []
    rcp.value.total = 0
    rcp.value.error = e?.response?.data?.message
      || '收件人明细加载失败，请点「重试」；若持续失败请联系管理员并提供追踪号。'
  } finally {
    rcp.value.loading = false
  }
}
function reloadRecipients() {
  rcp.value.page = 1
  loadRecipients()
}

/** 明细筛选切换（供空态"切回全部/回到第 1 页"动作与顶部下拉共用） */
function switchFilter(value) {
  rcp.value.filter = value
  rcp.value.page = 1
  loadRecipients()
}

/** 点统计卡"失败"直接筛出失败明细并滚到表格（S3 入口） */
async function jumpToFailed() {
  if (!stats.value.fail) return
  rcp.value.filter = 'failed'
  rcp.value.page = 1
  await loadRecipients()
  await nextTick()
  const el = document.querySelector('.detail-grid .page-card')
  if (el) el.scrollIntoView({ block: 'start', behavior: 'smooth' })
}
function buildBreakdown(obj) {
  const entries = Object.entries(obj || {})
    .map(([code, count]) => ({ code, count: Number(count) || 0 }))
    .sort((a, b) => b.count - a.count)
  const max = entries.reduce((m, e) => Math.max(m, e.count), 0) || 1
  const sum = entries.reduce((s, e) => s + e.count, 0) || 1
  return entries.map(e => ({
    code: e.code,
    count: e.count,
    pct: Math.round((e.count / sum) * 1000) / 10,   // 占失败总数的比例，用于文案
    barPct: Math.round((e.count / max) * 100)       // 相对最多一项的条宽
  }))
}

/** ---- 操作：暂停 / 恢复 / 取消 / 重试失败项 ---- */
async function act(kind) {
  const labels = { pause: '暂停发送', resume: '恢复发送', cancel: '取消批次' }
  try {
    await ElMessageBox.confirm(`确认${labels[kind]}？`, labels[kind], {
      confirmButtonText: '确认', cancelButtonText: '再想想', type: 'warning'
    })
  } catch { return }

  acting.value = true
  try {
    if (kind === 'pause') await api.pauseCampaign(campaign.value.batch_no)
    if (kind === 'resume') await api.resumeCampaign(campaign.value.batch_no)
    if (kind === 'cancel') await api.cancelCampaign(campaign.value.batch_no)
    ElMessage.success(`${labels[kind]}已提交`)
    await refreshOnce()
  } catch (e) {
    /* 409 等错误由拦截器提示 */
  } finally { acting.value = false }
}

async function retryFailed() {
  try {
    await ElMessageBox.confirm(
      `将把该批次 ${fmt(stats.value.fail)} 条失败明细重新排队投递（成功行不会重复发送）。确认继续？`,
      '重试失败项', { confirmButtonText: '重试', cancelButtonText: '取消', type: 'warning' }
    )
  } catch { return }

  acting.value = true
  try {
    const r = await api.retryFailed(campaign.value.batch_no)
    ElMessage.success(`已重新排队 ${r?.retried ?? stats.value.fail} 条`)
    await refreshOnce()
    await loadRecipients()
    startPolling()
  } catch (e) { /* 拦截器已提示 */ } finally { acting.value = false }
}

/**
 * F-6：重新构建收件人集合（构建失败/未构建时的自救入口）。
 *
 * 弹确认框说明意图（重建会清掉当前收件人集合重新拉取，但不会重复投递——该批次还没真正发送）。
 * 成功后立即刷新详情：build_status 会变回 building，按钮随之消失；
 * 若后端 409/422（状态已变化或不允许重建），由拦截器展示原因，本处只做轻量提示。
 */
async function rebuild() {
  try {
    await ElMessageBox.confirm(
      '该批次收件人集合构建失败或未完成，重新构建会重新拉取一次收件人并回填人数。' +
      '此操作不会重复投递邮件（批次尚未进入发送）。确认重新构建？',
      '重新构建收件人', { confirmButtonText: '重新构建', cancelButtonText: '取消', type: 'warning' }
    )
  } catch { return }

  acting.value = true
  try {
    const r = await api.rebuildCampaign(campaign.value.batch_no)
    ElMessage.success(r?.message || '已重新提交构建')
    await refreshOnce()
    startPolling()
  } catch (e) {
    // 409（building / 已终结）等由拦截器展示；refreshOnce 失败不阻塞
    await refreshOnce().catch(() => {})
  } finally { acting.value = false }
}

async function resend() {
  const cfg = await api.reuseCampaign(campaign.value.batch_no)
  sessionStorage.setItem('mailops_reuse', JSON.stringify({ ...cfg, batchNo: campaign.value.batch_no }))
  router.push('/target/' + campaign.value.batch_no)
}

watch(() => campaign.value.batch_no, () => {
  errorBreakdown.value = []
  rcp.value = { rows: [], total: 0, page: 1, size: 50, filter: 'all', loading: false, error: '' }
})

onMounted(loadPage)
</script>

<style scoped>
.sec-head {
  font-size: 14.5px; font-weight: 600; margin-bottom: 15px;
  display: flex; align-items: center; gap: 8px;
}
.hint { font-size: 12px; color: #8b9bb0; font-weight: 400; }
.rate-note {
  font-size: 12.5px; color: #5a6b80; font-weight: 400;
  background: #f4f7fb; border-radius: 6px; padding: 3px 10px;
}

.load-fail {
  text-align: center; padding: 56px 24px !important;
}
.fail-icon { font-size: 40px; color: #f79009; }
.fail-title { font-size: 17px; font-weight: 700; color: #1f2d3d; margin-top: 14px; }
.fail-desc { font-size: 13.5px; color: #6b7a90; line-height: 1.8; margin-top: 8px; }
.fail-trace { font-size: 12px; color: #a2b0c2; margin-top: 8px; }
.fail-actions { margin-top: 20px; display: flex; gap: 10px; justify-content: center; }

.sim-banner {
  background: #fdeceb; border: 1px solid #f7c9c6; border-left: 4px solid #f04438;
  border-radius: 10px; padding: 14px 18px; margin-bottom: 14px;
}
.sim-banner-main { display: flex; gap: 12px; align-items: flex-start; }
.sim-icon { color: #f04438; font-size: 20px; margin-top: 1px; }
.sim-title { font-size: 14.5px; font-weight: 700; color: #c0281d; }
.sim-desc { font-size: 13px; color: #8a3a34; line-height: 1.75; margin-top: 4px; }
.sim-reason { font-size: 12.5px; color: #a4635d; margin-top: 8px; padding-left: 32px; }

.paused-tag {
  font-size: 11.5px; background: #fef3e0; color: #a0713a;
  padding: 1px 8px; border-radius: 10px;
}
.mode-tag { font-size: 11.5px; padding: 1px 8px; border-radius: 10px; }
.mode-real { background: #e8f7ee; color: #34a853; }
.mode-sim { background: #fdeceb; color: #c0281d; }

.info-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(300px, 1fr)); gap: 14px 26px; }
.info-item { display: flex; font-size: 13px; }
.info-item span { width: 90px; color: #8b9bb0; flex-shrink: 0; }
.info-item b { color: #1f2d3d; font-weight: 500; word-break: break-all; }

/* 5 张卡在宽屏一行、窄屏自动折行，不留半排空洞 */
.stat-row {
  display: grid; grid-template-columns: repeat(auto-fit, minmax(168px, 1fr));
  gap: 14px; margin-bottom: 4px;
}
.stat-card {
  background: #fff; border: 1px solid #e6ebf2; border-radius: 10px;
  padding: 16px 18px; box-shadow: 0 2px 10px rgba(20,40,80,.05);
}
.stat-num { font-size: 24px; font-weight: 700; line-height: 1.2; }
.stat-lbl { font-size: 12.5px; color: #8b9bb0; margin-top: 4px; }
.stat-clickable { cursor: pointer; transition: box-shadow .15s, border-color .15s; }
.stat-clickable:hover { border-color: #f04438; box-shadow: 0 4px 14px rgba(240,68,56,.16); }
.stat-more { color: #f04438; margin-left: 4px; }
.progress-inner { font-size: 12.5px; font-weight: 600; color: #2f7cf6; }
.live-hint { font-size: 12px; color: #34a853; font-weight: 400; display: flex; align-items: center; gap: 5px; }
.live-dot {
  width: 7px; height: 7px; border-radius: 50%; background: #34a853;
  display: inline-block; animation: pulse 1.6s infinite;
}
@keyframes pulse { 0%,100% { opacity: 1 } 50% { opacity: .25 } }

.err-list { display: flex; flex-direction: column; gap: 10px; }
.err-item { display: grid; grid-template-columns: 190px 1fr 150px; align-items: center; gap: 12px; }
.err-code { font-size: 12.5px; font-weight: 600; color: #c0281d; word-break: break-all; }
.err-bar { height: 9px; background: #f4f6fa; border-radius: 5px; overflow: hidden; }
.err-bar-inner { height: 100%; background: linear-gradient(90deg, #f87a70, #f04438); border-radius: 5px; }
.err-cnt { font-size: 12.5px; color: #1f2d3d; text-align: right; }
.err-pct { color: #8b9bb0; }
.err-tip { margin-top: 14px; font-size: 12.5px; color: #6b7a90; line-height: 1.8; }

.detail-grid { display: grid; grid-template-columns: minmax(480px, 1fr) 420px; gap: 14px; align-items: start; }
.recv-list { font-size: 13px; }
.recv-row { display: flex; padding: 7px 0; border-bottom: 1px solid #f3f6fa; }
.recv-row span { width: 90px; color: #8b9bb0; flex-shrink: 0; }
.recv-row b { color: #1f2d3d; font-weight: 500; }
.picked-list { margin-top: 14px; border: 1px solid #e6ebf2; border-radius: 8px; overflow: hidden; }
.pk-title { padding: 9px 14px; font-size: 12.5px; font-weight: 600; background: #f7f9fc; color: #6b7a90; }
.pk-item { display: flex; gap: 12px; padding: 9px 14px; font-size: 13px; border-bottom: 1px solid #f3f6fa; }
.pk-item:last-child { border-bottom: none; }

.pager { display: flex; justify-content: space-between; align-items: center; margin-top: 14px; }
.mask-note {
  display: flex; align-items: center; gap: 6px; margin-top: 12px;
  font-size: 12px; color: #8b9bb0;
}
.rcp-tag { font-size: 11.5px; padding: 1px 8px; border-radius: 10px; background: #eef1f5; color: #6b7a90; }
/* F-7：明细空态固定高 160px，避免表格塌陷（界面设计 2.4） */
.tbl-empty { min-height: 160px; display: flex; align-items: center; justify-content: center; }
.tbl-empty :deep(.el-empty__description p) { font-size: 13px; color: #5f6d82; }
/* F-3/F-6：定时说明与构建失败原因（小字副标，不与主文案抢层级） */
.sched-at { font-size: 12px; color: #8b9bb0; font-weight: 400; }
.build-err { font-size: 12.5px; color: #8a3a34; font-weight: 400; margin-left: 6px; }
.r-sent { background: #e8f7ee; color: #34a853; }
.r-failed, .r-dead { background: #fdeceb; color: #f04438; }
.r-sending, .r-pending { background: #e8f1fe; color: #2f7cf6; }
.r-bounced { background: #fef3e0; color: #a0713a; }
.r-complained { background: #fdeceb; color: #c0281d; }
.err-code-text { font-weight: 600; color: #c0281d; margin-right: 6px; font-size: 12px; }
.err-msg-text { color: #6b7a90; font-size: 12px; }

@media (max-width: 1200px) {
  .stat-row { grid-template-columns: repeat(2, 1fr); }
  .detail-grid { grid-template-columns: 1fr; }
}
</style>
