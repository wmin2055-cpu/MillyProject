<template>
  <div>
    <!-- 模拟发送提示：提交前就告诉运营"这批不会真发"（技术方案 3.4） -->
    <el-alert v-if="simulated" type="warning" :closable="false" class="sim-banner" show-icon>
      <template #title>
        <b>当前后端为模拟发送模式</b>：提交后不会真实投递到收件人邮箱，只产生模拟结果。
      </template>
    </el-alert>

    <div class="page-card" style="margin-bottom:14px;display:flex;align-items:center;gap:12px">
      <el-button link @click="backToEditor">
        <el-icon><ArrowLeft /></el-icon> 返回编辑模板
      </el-button>
      <span style="font-size:17px;font-weight:600">群发用户选择</span>
      <div style="flex:1"></div>
      <span style="font-size:13px;color:#8b9bb0">
        邮件：{{ editorCfg.name || '未命名' }}
      </span>
    </div>

    <!-- 已选模板回显 -->
    <div class="page-card" style="margin-bottom:14px">
      <div class="sec-head"><span class="step">✓</span> 已选邮件模板</div>
      <div class="tpl-row">
        <div>
          <div style="font-weight:600">{{ editorCfg.name || '未命名邮件' }}</div>
          <div style="color:#8b9bb0;font-size:12.5px;margin-top:3px">
            主题：{{ editorCfg.subject || '（未填写）' }}
          </div>
          <div class="sender-line">
            <el-icon><Promotion /></el-icon>
            发件人邮箱：<b>{{ senderAddress }}</b>
          </div>
        </div>
        <div style="flex:1"></div>
        <el-button link type="primary" @click="backToEditor">返回编辑模板</el-button>
      </div>
    </div>

    <!-- 分类圈选 -->
    <div class="page-card" style="margin-bottom:14px">
      <div class="sec-head"><span class="step">1</span> 选择群发用户分类（阈值与「用户分类管理」同步）</div>
      <div class="seg-grid">
        <div v-for="s in segments" :key="s.id" class="seg-card" :class="{ picked: selected.includes(s.id) }"
             @click="toggleSeg(s.id)">
          <div class="seg-top">
            <el-checkbox :model-value="selected.includes(s.id)" @click.stop="toggleSeg(s.id)" />
            <span class="seg-name">{{ s.name }}</span>
          </div>
          <div class="seg-cond">{{ condText(s) }}</div>
          <div class="seg-cnt">{{ (s.cnt || 0).toLocaleString('zh-CN') }} 人</div>
        </div>
      </div>

      <div class="exclude-box">
        <div class="ex-title">排除规则</div>
        <div class="ex-list">
          <!-- F-4：已退订 / 内部账号是合规硬性规则，后端强制排除，界面上不允许取消勾选 -->
          <el-checkbox :model-value="true" disabled>排除已退订营销邮件的用户<span class="ex-lock">（强制）</span></el-checkbox>
          <el-checkbox v-model="exclude.recent7d">排除近 7 天已收到营销邮件的用户</el-checkbox>
          <el-checkbox :model-value="true" disabled>排除内部测试账号<span class="ex-lock">（强制）</span></el-checkbox>
        </div>
        <div class="ex-note">
          「已退订」与「内部账号」是硬性规则：由后端强制排除，界面上不可取消，也不受任何提交参数影响。
        </div>
      </div>
    </div>

    <!-- 单人添加 -->
    <div class="page-card" style="margin-bottom:14px">
      <div class="sec-head"><span class="step">+</span> 搜索并添加单个用户（选填）</div>
      <el-input v-model="kw" placeholder="输入昵称或邮箱关键字，不区分大小写" clearable
                style="max-width:420px" @input="onSearch" />
      <div v-if="candidates.length" class="cand-box">
        <div v-for="u in candidates" :key="u.id" class="cand-item" @click="addUser(u)">
          <div>
            <span class="cand-nick">{{ u.nick }}</span>
            <span class="cand-email">{{ u.email }}</span>
          </div>
          <div style="flex:1"></div>
          <span class="cand-tier">{{ u.tier }}</span>
          <span class="cand-credits">积分 {{ u.credits }}</span>
          <el-button link type="primary" size="small">添加</el-button>
        </div>
      </div>
      <div v-else-if="kw && searched" style="color:#8b9bb0;font-size:13px;margin-top:10px">无匹配用户</div>

      <div v-if="picked.length" class="picked-box">
        <div class="pk-title">已选单人（{{ picked.length }}）</div>
        <div v-for="(u, i) in picked" :key="u.id" class="pk-item">
          <span class="cand-nick">{{ u.nick }}</span>
          <span class="cand-email">{{ u.email }}</span>
          <span class="cand-credits">积分 {{ u.credits }}</span>
          <div style="flex:1"></div>
          <el-button link type="danger" size="small" @click="picked.splice(i, 1)">移除</el-button>
        </div>
      </div>
    </div>

    <!-- 发送设置 -->
    <div class="page-card" style="margin-bottom:14px">
      <div class="sec-head"><span class="step">2</span> 发送设置</div>
      <el-form label-width="100px" label-position="left">
        <el-form-item label="发送时机">
          <el-radio-group v-model="setting.scheduleType">
            <el-radio value="now">立即发送</el-radio>
            <el-radio value="scheduled">定时发送</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item v-if="setting.scheduleType === 'scheduled'" label="定时时间">
          <el-date-picker v-model="setting.scheduledAt" type="datetime"
                          placeholder="选择发送时间" format="YYYY-MM-DD HH:mm"
                          value-format="YYYY-MM-DDTHH:mm:ss+08:00" style="width:260px" />
          <span class="field-note" v-if="!setting.scheduledAt">未选择时间将无法提交</span>
        </el-form-item>
        <!-- F-3：定时能力已由后端调度器落地（B-5），这里如实说明「到点会发生什么」，不承诺做不到的事 -->
        <el-form-item v-if="setting.scheduleType === 'scheduled'" label=" ">
          <span class="field-note sched-note">
            到点后自动开始发送，收件人名单在到点时构建；开始前可在详情页「取消批次」。
            定时时间必须晚于当前时间（否则后端拒绝）。
          </span>
        </el-form-item>
        <el-form-item label="发送速率">
          <el-select v-model="setting.rate" style="width:220px">
            <el-option v-for="r in RATES" :key="r" :value="r" :label="r + ' 封 / 小时'" />
          </el-select>
        </el-form-item>
        <el-form-item label="邮件优先级">
          <el-select v-model="setting.priority" style="width:220px">
            <el-option value="normal" label="普通" />
            <el-option value="high" label="高优先级" />
          </el-select>
        </el-form-item>
      </el-form>
    </div>

    <!-- 汇总条 -->
    <div class="sum-bar">
      <div class="sum-left">
        <span class="sum-label">{{ estimateNote }}</span>
        <span class="sum-num">{{ estimate.total.toLocaleString('zh-CN') }}</span>
        <span class="sum-detail">
          （分类 {{ estimate.segmentTotal.toLocaleString('zh-CN') }} − 排除 {{ estimate.excluded.toLocaleString('zh-CN') }}
          <span v-if="picked.length"> + 单独选择 {{ picked.length }}</span>）
        </span>
      </div>
      <div class="sum-right">
        <span v-if="estimate.total === 0" style="color:#f04438;font-size:13px;margin-right:12px">
          请至少选择一个分类或添加单人
        </span>
        <el-button type="primary" size="large" :disabled="estimate.total === 0 || !canSend"
                   @click="confirmSend">
          确认群发
        </el-button>
      </div>
    </div>

    <!-- 二次确认弹窗 -->
    <el-dialog v-model="confirmVisible" title="确认群发邮件" width="580px">
      <div class="modal-warn">
        群发操作将面向所选用户分类批量发送营销邮件，请确认文案、人群与发送时间无误；发送后不可撤回。
      </div>
      <div v-if="simulated" class="modal-sim">
        当前为<b>模拟发送模式</b>，确认后不会真实投递。
      </div>
      <div class="confirm-detail">
        <div class="cd-row"><span>邮件模板</span><b>{{ editorCfg.name }}</b></div>
        <div class="cd-row"><span>邮件主题</span><b>{{ editorCfg.subject || '（未填写）' }}</b></div>
        <div class="cd-row"><span>发件人</span><b>{{ senderAddress }}</b></div>
        <div class="cd-row"><span>收件人数量</span><b>{{ estimate.total.toLocaleString('zh-CN') }} 人</b></div>
        <div class="cd-row"><span>目标分类</span><b>{{ selectedNames || '仅单人' }}</b></div>
        <div class="cd-row" v-if="picked.length"><span>单独添加</span><b>{{ picked.length }} 人</b></div>
        <div class="cd-row"><span>发送时机</span><b>{{ setting.scheduleType === 'now' ? '立即发送' : '定时 ' + (setting.scheduledAt || '未选时间') }}</b></div>
        <div class="cd-row"><span>排除规则</span><b>{{ excludeText }}</b></div>
        <div class="cd-row"><span>发送速率</span><b>{{ setting.rate }} 封 / 小时</b></div>
      </div>

      <el-alert v-if="driftWarn" type="warning" :closable="false" style="margin-top:14px">
        {{ driftWarn }}
      </el-alert>

      <template #footer>
        <el-button @click="confirmVisible = false">再检查一下</el-button>
        <el-button type="success" :loading="submitting" @click="doSend">确认发送</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { ref, reactive, computed, onMounted, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { api } from '../api'
import { useAuthStore } from '../stores/auth'

const router = useRouter()
const auth = useAuthStore()
const RATES = [1000, 3000, 5000, 10000]
/** 后端提交阈值（CampaignController：>50000 人必须带 confirmed=true，否则 422） */
const LARGE_BATCH_THRESHOLD = 50000

const editorCfg = ref({})
const segments = ref([])
const selected = ref([])
const picked = ref([])
const kw = ref('')
const candidates = ref([])
const searched = ref(false)
const confirmVisible = ref(false)
const submitting = ref(false)
const simulated = ref(false)
const driftWarn = ref('')

/**
 * 排除规则：已退订 / 内部账号是合规硬性规则，恒为 true（后端也强制排除），
 * 界面上渲染为不可取消的勾选框，提交时仍显式带上，口径与后端一致。
 */
const exclude = reactive({ unsubscribed: true, recent7d: false, internal: true })
const setting = reactive({ scheduleType: 'now', scheduledAt: null, rate: 1000, priority: 'normal' })
const estimate = reactive({ segmentTotal: 0, excluded: 0, pickedCount: 0, total: 0, exact: true })

/** 只有 campaign:send 才能提交群发；无权限时按钮不渲染/不可用（M1-AC4） */
const canSend = computed(() => auth.can('campaign:send'))

const senderAddress = computed(() => {
  const s = editorCfg.value.sender || ''
  const m = s.match(/<([^>]+)>/)
  return m ? m[1] : (s || '未配置发件人')
})

/** 人数口径必须说明来源：真实明细 / 估算（M2 禁止用系数估算人数） */
const estimateNote = computed(() =>
  estimate.exact ? '预计收件人总数（真实明细口径）' : '预计收件人总数（估算值）'
)

function condText(s) {
  const unit = s.unit === '积分' ? '积分' : '天'
  const pre = s.unit === '积分' ? '剩余积分' : '未登录时长'
  if (s.op === 'fixed') return '累计付费金额 = 0'
  if (s.op === 'gte') return `${pre} ≥ ${s.min_val} ${unit}`
  return `${pre} ${s.min_val} ~ ${s.max_val} ${unit}`
}

const selectedNames = computed(() =>
  segments.value.filter(s => selected.value.includes(s.id)).map(s => s.name).join(' / ')
)
const excludeText = computed(() => {
  const hard = ['已退订', '内部账号']
  const on = hard.slice()
  if (exclude.recent7d) on.push('近7天已收')
  return `强制排除 ${hard.join('、')}` + (exclude.recent7d ? ' + 近7天已收' : '')
})

function toggleSeg(id) {
  const i = selected.value.indexOf(id)
  if (i >= 0) selected.value.splice(i, 1)
  else selected.value.push(id)
}

let searchTimer = null
function onSearch() {
  clearTimeout(searchTimer)
  searchTimer = setTimeout(async () => {
    if (!kw.value.trim()) { candidates.value = []; searched.value = false; return }
    try {
      candidates.value = await api.pickUsers(kw.value.trim())
      searched.value = true
    } catch (e) {
      candidates.value = []
      searched.value = true
    }
  }, 300)
}
function addUser(u) {
  if (picked.value.some(p => p.id === u.id)) { ElMessage.warning('该用户已添加'); return }
  picked.value.push({ ...u })
  kw.value = ''
  candidates.value = []
  searched.value = false
}

/** 人数实时估算：去重并集 */
let estSeq = 0
async function refreshEstimate() {
  // 无任何选择时后端返回 422（空选择校验）；此时人数应归零，而不是残留上一次的估算值
  if (!selected.value.length && !picked.value.length) {
    estSeq++                       // 作废在途请求，避免旧响应把 0 又改回去
    Object.assign(estimate, { segmentTotal: 0, excluded: 0, pickedCount: 0, total: 0, exact: true })
    return
  }
  const seq = ++estSeq
  try {
    const r = await api.estimate({
      segments: selected.value,
      pickedUsers: picked.value,
      excludeRules: exclude
    })
    if (seq !== estSeq) return       // 期间选择又变了，丢弃这次结果
    Object.assign(estimate, {
      segmentTotal: Number(r.segmentTotal ?? 0),
      excluded: Number(r.excluded ?? 0),
      pickedCount: Number(r.pickedCount ?? 0),
      total: Number(r.total ?? 0),
      // 后端若标注真实明细口径则用 exact=true；未标注时按估算展示，不误导
      exact: r.exact !== false && r.basis !== 'estimated'
    })
  } catch (e) {
    /* 拦截器已提示 */
  }
}

async function confirmSend() {
  if (!canSend.value) return
  if (setting.scheduleType === 'scheduled') {
    if (!setting.scheduledAt) {
      ElMessage.warning('请选择定时发送时间')
      return
    }
    // F-3：后端对过去时间返回 422；前端提前拦住，避免运营填完一整套再被打回
    const at = new Date(setting.scheduledAt)
    if (!isNaN(at.getTime()) && at.getTime() - Date.now() < 60 * 1000) {
      ElMessage.warning('定时时间必须晚于当前时间（至少 1 分钟后），请重新选择')
      return
    }
  }
  await refreshEstimate()

  // 提交前二次校验：展示值与实时统计差异，由 estimate 的 recheck 字段给出（S1-AC2）
  driftWarn.value = ''
  confirmVisible.value = true
  try {
    const rc = await api.estimate({
      segments: selected.value,
      pickedUsers: picked.value,
      excludeRules: exclude,
      recheck: true
    })
    if (rc && rc.driftPct != null && Math.abs(rc.driftPct) > 5) {
      driftWarn.value = `人数已变化：展示 ${Number(rc.displayed ?? estimate.total).toLocaleString('zh-CN')} 人，` +
        `最新统计 ${Number(rc.total ?? 0).toLocaleString('zh-CN')} 人（差异 ${rc.driftPct}%）。` +
        `请确认后再发送，避免发到预期之外的收件人。`
      estimate.total = Number(rc.total ?? estimate.total)
    }
  } catch (e) {
    /* 后端未提供二次校验时不阻塞提交 */
  }
}

/**
 * F-2：大批次（>5 万人）二次确认。
 *
 * 后端 CampaignController 对 estimate > 50000 的提交要求 confirmed=true，否则 422。
 * 此前 P4 从不传该参数，运营选超 5 万人后怎么点都提交不了（死路）。
 * 这里做真正的二次确认：弹框写明「本批次 X 人，超过 5 万，确认继续？」，
 * 确认后带 confirmed=true 提交；取消则停在当前页，不做任何提交。
 */
const confirmedLarge = ref(false)

/** 弹一次大批次确认；返回 true 表示用户确认继续 */
async function askLargeBatchConfirm(total) {
  const text = `本批次 ${total.toLocaleString('zh-CN')} 人，超过 5 万人阈值。` +
    '大批量群发影响面大且发送后不可撤回，请再次确认收件人范围与文案无误。确认继续提交？'
  try {
    await ElMessageBox.confirm(text, '大批次二次确认', {
      confirmButtonText: '确认继续提交',
      cancelButtonText: '返回检查',
      type: 'warning',
      distinguishCancelAndClose: true
    })
    return true
  } catch (e) {
    return false
  }
}

async function doSend() {
  if (!canSend.value) return
  const total = Number(estimate.total || 0)
  if (total > LARGE_BATCH_THRESHOLD && !confirmedLarge.value) {
    if (!(await askLargeBatchConfirm(total))) return
    confirmedLarge.value = true
  }

  submitting.value = true
  let retried = false
  try {
    const payload = {
      templateId: editorCfg.value.templateId,
      name: editorCfg.value.name,
      type: editorCfg.value.type,
      subject: editorCfg.value.subject,
      sender: editorCfg.value.sender,
      blocks: editorCfg.value.blocks,
      segments: selected.value,
      pickedUsers: picked.value,
      excludeRules: exclude,
      scheduleType: setting.scheduleType,
      scheduledAt: setting.scheduledAt,
      rate: setting.rate,
      priority: setting.priority
    }
    if (total > LARGE_BATCH_THRESHOLD) payload.confirmed = true

    let r
    try {
      r = await api.createCampaign(payload)
    } catch (e) {
      // 展示人数与后端实时统计有偏差时，后端可能判定超阈值而前端没弹二次确认：
      // 此时补一次确认并带 confirmed 重投，而不是让运营卡在 422 上无路可走。
      if (!isLargeBatchRejected(e) || confirmedLarge.value) throw e
      const latest = Number((e?.response?.data?.errors || []).join(' ').match(/(\d+)\s*人/)?.[1]
        || estimate.total || 0)
      if (!(await askLargeBatchConfirm(latest))) return
      confirmedLarge.value = true
      payload.confirmed = true
      retried = true
      r = await api.createCampaign(payload)
    }

    confirmVisible.value = false
    confirmedLarge.value = false
    sessionStorage.removeItem('mailops_editor')
    const batchNo = r.batchNo || r.batch_no
    ElMessage.success(`已受理：${batchNo}${r.total ? `（${Number(r.total).toLocaleString('zh-CN')} 人）` : ''}`)
    router.push('/detail/' + batchNo)
  } catch (e) {
    // 其余 422（分区不存在 / 分类为空 / 服务商未配置）由拦截器展示后端文案，弹窗保持打开便于修改
    if (retried) confirmedLarge.value = false
  } finally { submitting.value = false }
}

/** 后端因超过 5 万人阈值拒绝（同时兼容 message 与 errors 两种错误体） */
function isLargeBatchRejected(e) {
  if (e?.response?.status !== 422) return false
  const data = e.response.data || {}
  const text = [data.message, ...(Array.isArray(data.errors) ? data.errors : [])]
    .filter(Boolean).join(' ')
  return /50000|5\s*万/.test(text)
}

function backToEditor() {
  router.push('/editor/' + (editorCfg.value.templateId || ''))
}

watch([selected, picked, exclude], refreshEstimate, { deep: true })

onMounted(async () => {
  try {
    const h = await api.health()
    simulated.value = (h.mailMode || h.mode) === 'simulated'
  } catch (e) { /* 忽略 */ }

  try {
    // 分类卡上的人数必须并上 /segments/stats 的真实明细统计：
    // /segments 只返回分类定义（无 cnt），只取它会让人数全部显示 0 人，
    // 与「用户分类管理」页显示的真实人数互相矛盾（上线验收时按实测暴露）。
    const [defs, stats] = await Promise.all([api.listSegments(), api.segmentStats()])
    const cntById = Object.fromEntries((stats || []).map(s => [s.segment_id, s.cnt]))
    segments.value = (defs || []).map(d => ({ ...d, cnt: cntById[d.id] ?? 0 }))
  } catch (e) { /* 拦截器已提示 */ }

  const raw = sessionStorage.getItem('mailops_editor')
  if (raw) {
    try { editorCfg.value = JSON.parse(raw) } catch { editorCfg.value = {} }
  } else {
    // 再次群发场景：从 reuse 取
    const reuse = sessionStorage.getItem('mailops_reuse')
    if (reuse) {
      try {
        const r = JSON.parse(reuse)
        editorCfg.value = {
          name: r.name, type: r.type, subject: r.subject, sender: r.sender,
          blocks: (() => { try { return JSON.parse(r.blocks) } catch { return [] } })(),
          templateId: null
        }
        selected.value = JSON.parse(r.segments) || []
        picked.value = JSON.parse(r.picked_users) || []
        Object.assign(exclude, JSON.parse(r.exclude_rules) || {})
        setting.rate = r.rate_per_hour || 1000
        setting.priority = r.priority || 'normal'
      } catch (e) { /* 忽略坏数据 */ }
    }
  }
  await refreshEstimate()
})
</script>

<style scoped>
.sec-head {
  font-size: 14.5px; font-weight: 600; margin-bottom: 16px;
  display: flex; align-items: center; gap: 9px;
}
.step {
  width: 21px; height: 21px; border-radius: 50%; background: #2f7cf6; color: #fff;
  display: flex; align-items: center; justify-content: center; font-size: 12px; flex-shrink: 0;
}
.tpl-row { display: flex; align-items: center; }
.sender-line {
  display: flex; align-items: center; gap: 5px;
  font-size: 12.5px; color: #6b7a90; margin-top: 5px;
}
.sender-line b { color: #2f7cf6; }
.seg-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(230px, 1fr)); gap: 12px; }
.seg-card {
  border: 1.5px solid #e6ebf2; border-radius: 9px; padding: 13px 15px; cursor: pointer;
  transition: all .15s; background: #fbfcfe;
}
.seg-card:hover { border-color: #a8c7f7; }
.seg-card.picked { border-color: #2f7cf6; background: #f2f7ff; }
.seg-top { display: flex; align-items: center; gap: 9px; margin-bottom: 7px; }
.seg-name { font-size: 13.5px; font-weight: 600; }
.seg-cond { font-size: 12.5px; color: #6b7a90; margin-bottom: 6px; }
.seg-cnt { font-size: 12.5px; color: #2f7cf6; font-weight: 600; }
.exclude-box { margin-top: 18px; padding-top: 16px; border-top: 1px dashed #e6ebf2; }
.ex-title { font-size: 13px; font-weight: 600; color: #6b7a90; margin-bottom: 10px; }
.ex-list { display: flex; gap: 26px; flex-wrap: wrap; }
.ex-note { font-size: 12px; color: #a0713a; margin-top: 10px; line-height: 1.7; }
/* F-4：强制排除项的「（强制）」标记，禁用态下仍清晰可读 */
.ex-lock { color: #a0713a; font-size: 12px; margin-left: 2px; }
.cand-box, .picked-box { margin-top: 12px; border: 1px solid #e6ebf2; border-radius: 8px; overflow: hidden; }
.picked-box { border-color: #cfe0fa; background: #fafcff; }
.pk-title { padding: 9px 14px; font-size: 12.5px; font-weight: 600; color: #2f7cf6; background: #f2f7ff; }
.cand-item, .pk-item {
  display: flex; align-items: center; gap: 14px; padding: 10px 14px;
  border-bottom: 1px solid #f0f4f9; cursor: pointer; font-size: 13px;
}
.cand-item:last-child, .pk-item:last-child { border-bottom: none; }
.cand-item:hover { background: #f7fafe; }
.cand-nick { font-weight: 600; margin-right: 10px; }
.cand-email { color: #8b9bb0; font-size: 12.5px; }
.cand-tier { color: #6b7a90; font-size: 12px; margin-right: 10px; }
.cand-credits { color: #f79009; font-size: 12px; }
.field-note { font-size: 12px; color: #8b9bb0; margin-left: 10px; }
/* F-3：定时发送说明（多行，独占一行，不挤在日期选择器右侧） */
.sched-note { display: block; margin-left: 0; line-height: 1.7; }
.sum-bar {
  position: sticky; bottom: 0; background: #fff; border: 1px solid #e6ebf2;
  border-radius: 10px; padding: 15px 20px; display: flex; align-items: center;
  box-shadow: 0 -2px 12px rgba(20,40,80,.08);
}
.sum-left { display: flex; align-items: baseline; gap: 10px; }
.sum-label { font-size: 13px; color: #6b7a90; }
.sum-num { font-size: 24px; font-weight: 700; color: #2f7cf6; }
.sum-detail { font-size: 12.5px; color: #8b9bb0; }
.sum-right { margin-left: auto; display: flex; align-items: center; }
.modal-warn {
  background: #fffbf0; border: 1px solid #ffe4b3; border-radius: 6px;
  padding: 11px 14px; font-size: 13px; color: #a0713a; line-height: 1.7; margin-bottom: 12px;
}
.modal-sim {
  background: #fdeceb; border: 1px solid #f7c9c6; border-radius: 6px;
  padding: 10px 14px; font-size: 13px; color: #c0281d; line-height: 1.7; margin-bottom: 14px;
}
.confirm-detail { font-size: 13px; line-height: 2.2; }
.cd-row { display: flex; }
.cd-row span { width: 100px; color: #8b9bb0; flex-shrink: 0; }
.cd-row b { color: #1f2d3d; font-weight: 600; word-break: break-all; }
.sim-banner { margin-bottom: 14px; }
</style>
