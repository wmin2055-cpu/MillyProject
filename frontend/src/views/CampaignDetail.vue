<template>
  <div v-loading="loading">
    <div class="page-card" style="margin-bottom:14px;display:flex;align-items:center;gap:12px">
      <el-button link @click="$router.push('/campaigns')">
        <el-icon><ArrowLeft /></el-icon> 返回列表
      </el-button>
      <span style="font-size:17px;font-weight:600">发送详情</span>
      <span style="color:#8b9bb0;font-size:12.5px">{{ campaign.batch_no }}</span>
      <div style="flex:1"></div>
      <span class="status-tag" :class="'s-' + uiStatus(campaign.status)">{{ uiStatus(campaign.status) }}</span>
    </div>

    <!-- 基础信息 -->
    <div class="page-card" style="margin-bottom:14px">
      <div class="sec-head">基础信息</div>
      <div class="info-grid">
        <div class="info-item"><span>邮件名称</span><b>{{ campaign.name }}</b></div>
        <div class="info-item"><span>批次号</span><b>{{ campaign.batch_no }}</b></div>
        <div class="info-item"><span>邮件类型</span>
          <b><span class="type-tag" :class="'t-' + campaign.type">{{ campaign.type }}</span></b>
        </div>
        <div class="info-item"><span>邮件主题</span><b>{{ campaign.subject }}</b></div>
        <div class="info-item"><span>发件人</span><b>{{ campaign.sender }}</b></div>
        <div class="info-item"><span>发送时间</span><b>{{ campaign.send_time }}</b></div>
      </div>
    </div>

    <!-- 效果统计 -->
    <div class="stat-row">
      <div class="stat-card">
        <div class="stat-num">{{ fmt(campaign.total) }}</div>
        <div class="stat-lbl">收件人总数</div>
      </div>
      <div class="stat-card">
        <div class="stat-num" style="color:#34a853">{{ fmt(campaign.ok_cnt) }}</div>
        <div class="stat-lbl">发送成功</div>
      </div>
      <div class="stat-card">
        <div class="stat-num" style="color:#f04438">{{ fmt(campaign.fail_cnt) }}</div>
        <div class="stat-lbl">发送失败</div>
      </div>
      <div class="stat-card">
        <div class="stat-num" style="color:#2f7cf6">{{ campaign.reach_rate || 0 }}%</div>
        <div class="stat-lbl">送达率</div>
      </div>
    </div>

    <div class="detail-grid">
      <!-- 邮件内容 -->
      <div class="page-card">
        <div class="sec-head"><el-icon><Message /></el-icon> 邮件内容</div>
        <div class="email-frame">
          <div class="preview-subject">Subject：{{ campaign.subject }}</div>
          <iframe ref="iframeRef" style="height:560px" />
        </div>
      </div>

      <!-- 收件人信息 -->
      <div class="page-card">
        <div class="sec-head"><el-icon><User /></el-icon> 群发收件人</div>
        <div class="recv-list">
          <div class="recv-row"><span>目标分类</span><b>{{ segNames }}</b></div>
          <div class="recv-row"><span>单独添加</span><b>{{ pickedList.length ? pickedList.length + ' 人' : '无' }}</b></div>
          <div class="recv-row"><span>排除规则</span><b>{{ excludeText }}</b></div>
          <div class="recv-row"><span>发送速率</span><b>{{ campaign.rate_per_hour }} 封 / 小时</b></div>
          <div class="recv-row"><span>优先级</span><b>{{ campaign.priority === 'high' ? '高优先级' : '普通' }}</b></div>
          <div class="recv-row"><span>发送方式</span><b>{{ campaign.schedule_type === 'scheduled' ? '定时发送' : '立即发送' }}</b></div>
        </div>

        <div v-if="pickedList.length" class="picked-list">
          <div class="pk-title">单独添加的收件人</div>
          <div v-for="u in pickedList" :key="u.id" class="pk-item">
            <span style="font-weight:600">{{ u.nick }}</span>
            <span style="color:#8b9bb0;font-size:12.5px">{{ u.email }}</span>
          </div>
        </div>

        <el-alert type="info" :closable="false" style="margin-top:16px">
          逐条收件人明细本期不展示，列入后续迭代（见 PRD 第 8 节）。
        </el-alert>

        <el-alert v-if="campaign.status === 'sending'" type="warning" :closable="false" style="margin-top:12px">
          当前为<b>原型演示</b>：未接入真实邮件服务商，发送成功/失败数暂不回传。
          接入 DirectMail / SendGrid 等并配置回调后，此处将展示真实送达数据。
        </el-alert>

        <div style="margin-top:16px">
          <el-button @click="resend" style="width:100%">基于此配置再次群发</el-button>
        </div>
      </div>
    </div>
  </div>
</template>

<script setup>
import { ref, computed, onMounted, nextTick } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { api } from '../api'

const route = useRoute()
const router = useRouter()
const campaign = ref({})
const loading = ref(false)
const iframeRef = ref(null)

const fmt = n => (n ?? 0).toLocaleString()
const uiStatus = s => ({
  sent: '已发送', partial: '已发送', sending: '发送中', paused: '发送中',
  scheduled: '定时待发送', failed: '发送失败'
}[s] || s)

const segNames = computed(() => {
  let ids = []
  try { ids = JSON.parse(campaign.value.segments || '[]') } catch {}
  const defs = campaign.value.segment_defs || []
  if (!ids.length) return '仅单人添加'
  return ids.map(id => defs.find(d => d.id === id)?.name || id).join(' / ')
})
const pickedList = computed(() => {
  try { return JSON.parse(campaign.value.picked_users || '[]') } catch { return [] }
})
const excludeText = computed(() => {
  let r = {}
  try { r = JSON.parse(campaign.value.exclude_rules || '{}') } catch {}
  const on = []
  if (r.unsubscribed) on.push('已退订')
  if (r.recent7d) on.push('近7天已收')
  if (r.internal) on.push('内部账号')
  return on.length ? '排除 ' + on.join('、') : '不排除'
})

async function resend() {
  const cfg = await api.reuseCampaign(campaign.value.batch_no)
  sessionStorage.setItem('mailops_reuse', JSON.stringify({ ...cfg, batchNo: campaign.value.batch_no }))
  router.push('/target/' + campaign.value.batch_no)
}

onMounted(async () => {
  loading.value = true
  try {
    campaign.value = await api.getCampaign(route.params.batchNo)
    await nextTick()
    if (iframeRef.value) {
      iframeRef.value.srcdoc = campaign.value.rendered_html ||
        '<body style="background:#170a1e;color:#8b7a99;font-family:sans-serif;padding:40px;text-align:center">该批次未保存渲染快照</body>'
    }
  } finally { loading.value = false }
})
</script>

<style scoped>
.sec-head {
  font-size: 14.5px; font-weight: 600; margin-bottom: 15px;
  display: flex; align-items: center; gap: 8px;
}
.info-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(280px, 1fr)); gap: 14px 26px; }
.info-item { display: flex; font-size: 13px; }
.info-item span { width: 90px; color: #8b9bb0; flex-shrink: 0; }
.info-item b { color: #1f2d3d; font-weight: 500; }
.stat-row { display: grid; grid-template-columns: repeat(4, 1fr); gap: 14px; margin-bottom: 14px; }
.stat-card {
  background: #fff; border: 1px solid #e6ebf2; border-radius: 10px;
  padding: 18px 20px; box-shadow: 0 2px 10px rgba(20,40,80,.05);
}
.stat-num { font-size: 26px; font-weight: 700; line-height: 1.2; }
.stat-lbl { font-size: 12.5px; color: #8b9bb0; margin-top: 4px; }
.detail-grid { display: grid; grid-template-columns: minmax(400px, 1fr) 400px; gap: 14px; align-items: start; }
.recv-list { font-size: 13px; }
.recv-row { display: flex; padding: 7px 0; border-bottom: 1px solid #f3f6fa; }
.recv-row span { width: 90px; color: #8b9bb0; flex-shrink: 0; }
.recv-row b { color: #1f2d3d; font-weight: 500; }
.picked-list { margin-top: 14px; border: 1px solid #e6ebf2; border-radius: 8px; overflow: hidden; }
.pk-title { padding: 9px 14px; font-size: 12.5px; font-weight: 600; background: #f7f9fc; color: #6b7a90; }
.pk-item {
  display: flex; gap: 12px; padding: 9px 14px; font-size: 13px;
  border-bottom: 1px solid #f3f6fa;
}
.pk-item:last-child { border-bottom: none; }
</style>