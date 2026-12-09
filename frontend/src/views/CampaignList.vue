<template>
  <div>
    <!-- 模拟发送模式横幅：mode=simulated 时不能让用户以为真发了（技术方案 3.4） -->
    <el-alert v-if="simulated" type="warning" :closable="false" class="mode-banner" show-icon>
      <template #title>
        <b>当前为模拟发送模式</b>：后端未接入真实邮件服务商，提交的邮件不会真实投递，
        成功数只是"模拟成功"，不能当作送达结果。
      </template>
      <div class="mode-additional">{{ mailConfigError || '如需真实投递，请管理员配置发信通道（SMTP / DirectMail）后重启服务。' }}</div>
    </el-alert>

    <div class="page-card" style="margin-bottom:14px">
      <div class="filter-bar">
        <div class="filter-item">
          <label>关键词</label>
          <el-input v-model="filters.kw" placeholder="邮件名称 / 主题 / 批次号" clearable
                    style="width:260px" @keyup.enter="reload" />
        </div>
        <div class="filter-item">
          <label>类型</label>
          <el-select v-model="filters.type" style="width:150px">
            <el-option v-for="t in TYPES" :key="t" :label="t" :value="t" />
          </el-select>
        </div>
        <div class="filter-item">
          <label>状态</label>
          <el-select v-model="filters.status" style="width:150px">
            <el-option v-for="s in STATUS_OPTIONS" :key="s" :label="s" :value="s" />
          </el-select>
        </div>
        <el-button type="primary" @click="reload">查询</el-button>
        <el-button @click="resetFilters">重置</el-button>
        <div style="flex:1"></div>
        <!-- 无群发权限（只读角色）不渲染新建入口（M1-AC4） -->
        <el-button v-if="auth.can('campaign:send')" type="primary" @click="$router.push('/editor')">
          <el-icon style="margin-right:4px"><Plus /></el-icon>新建群发任务
        </el-button>
      </div>
    </div>

    <div class="page-card">
      <el-table :data="rows" v-loading="loading" style="width:100%" :header-cell-style="{background:'#f7f9fc'}">
        <el-table-column label="邮件名称 / 发送批次" min-width="230">
          <template #default="{ row }">
            <div style="font-weight:600">{{ row.name }}</div>
            <div style="color:#8b9bb0;font-size:12px;margin-top:2px">{{ row.batch_no }}</div>
          </template>
        </el-table-column>
        <el-table-column label="类型" width="110">
          <template #default="{ row }">
            <span class="type-tag" :class="'t-' + row.type">{{ row.type }}</span>
          </template>
        </el-table-column>
        <el-table-column prop="subject" label="邮件主题" min-width="200" show-overflow-tooltip />
        <el-table-column label="目标用户分类" min-width="170">
          <template #default="{ row }">
            <div class="seg-cell" :title="segNames(row.segments)">{{ segNames(row.segments) }}</div>
            <div v-if="pickedCount(row.picked_users) > 0" style="color:#e12ce0;font-size:12px;margin-top:2px">
              单独选择 {{ pickedCount(row.picked_users) }} 人
            </div>
          </template>
        </el-table-column>
        <el-table-column label="收件人" width="150" align="right">
          <template #default="{ row }">
            <div style="font-weight:600">{{ fmt(row.total) }}</div>
            <div style="font-size:12px;color:#8b9bb0">
              <span style="color:#34a853">成功 {{ fmt(row.ok_cnt) }}</span>

              <!-- partial 的失败数必须显著标红（M5-AC5） -->
              <span :style="row.fail_cnt ? 'color:#f04438;font-weight:600' : ''">
                ・失败 {{ fmt(row.fail_cnt) }}
              </span>
            </div>
            <el-progress v-if="isRunning(row.status)" :percentage="progressOf(row)" :stroke-width="4"
                         :show-text="false" style="margin-top:5px" />
          </template>
        </el-table-column>
        <el-table-column label="发送状态" width="150">
          <template #default="{ row }">
            <span class="status-cell">
              <span class="status-tag" :class="'s-' + uiStatus(row.status)">{{ uiStatus(row.status) }}</span>
              <span v-if="row.mode === 'simulated'" class="sim-tag">模拟</span>
            </span>
          </template>
        </el-table-column>
        <el-table-column label="发送时间" width="150">
          <template #default="{ row }">
            <span :style="row.schedule_type === 'scheduled' ? 'color:#f79009' : ''">
              {{ row.send_time }}<span v-if="row.schedule_type === 'scheduled'">（计划）</span>
            </span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="190" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click="$router.push('/detail/' + row.batch_no)">查看</el-button>
            <el-button v-if="auth.can('campaign:send')" link type="primary" size="small"
                       @click="resend(row)">再次群发</el-button>
            <!-- 删除批次需要 batch:delete（管理员专属） -->
            <el-button v-if="auth.can('batch:delete')" link type="danger" size="small"
                       @click="remove(row)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>

      <div class="pager">
        <span style="color:#6b7a90;font-size:13px">共 {{ total }} 条</span>
        <el-pagination background layout="sizes, prev, pager, next" :total="total"
                       v-model:current-page="filters.page" v-model:page-size="filters.size"
                       :page-sizes="[20, 50]" @change="load" />
      </div>
    </div>
  </div>
</template>

<script setup>
import { ref, reactive, onMounted, onBeforeUnmount } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { api } from '../api'
import { useAuthStore } from '../stores/auth'
import { STATUS_OPTIONS, uiStatus, isRunning } from '../utils/status'

const router = useRouter()
const auth = useAuthStore()
const TYPES = ['全部', '回流促活', '营销转化', '活动通知', '系统通知']

const filters = reactive({ kw: '', type: '全部', status: '全部', page: 1, size: 20 })
const rows = ref([])
const total = ref(0)
const loading = ref(false)
const segDefs = ref([])

const simulated = ref(false)
const mailConfigError = ref('')

const fmt = n => (n ?? 0).toLocaleString('zh-CN')

function parseJson(s, def) {
  try { return JSON.parse(s || '') } catch { return def }
}
function segIds(raw) {
  const v = parseJson(raw, [])
  return Array.isArray(v) ? v : []
}
function segNames(raw) {
  const ids = segIds(raw)
  if (!ids.length) return '—'
  return ids.map(id => segDefs.value.find(d => d.id === id)?.name || id).join(' / ')
}
function pickedCount(raw) {
  const v = parseJson(raw, [])
  return Array.isArray(v) ? v.length : 0
}
function progressOf(row) {
  const t = row.total || 0
  if (!t) return 0
  const done = (row.ok_cnt || 0) + (row.fail_cnt || 0)
  return Math.min(100, Math.round((done * 100) / t))
}

async function load() {
  loading.value = true
  try {
    const r = await api.listCampaigns({
      kw: filters.kw || undefined,
      type: filters.type,
      status: filters.status,
      page: filters.page,
      size: filters.size
    })
    rows.value = r.rows || []
    total.value = r.total || 0
  } catch (e) {
    /* api 拦截器已提示 */
  } finally {
    loading.value = false
  }
}
function reload() { filters.page = 1; load() }
function resetFilters() {
  filters.kw = ''; filters.type = '全部'; filters.status = '全部'; filters.page = 1
  load()
}

async function resend(row) {
  const cfg = await api.reuseCampaign(row.batch_no)
  sessionStorage.setItem('mailops_reuse', JSON.stringify({ ...cfg, batchNo: row.batch_no }))
  router.push('/target/' + row.batch_no)
}

async function remove(row) {
  await ElMessageBox.confirm(
    `确认删除批次 ${row.batch_no}（${row.name}）？该操作不可恢复。`,
    '删除确认', { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' }
  )
  await api.deleteCampaign(row.batch_no)
  ElMessage.success('已删除')
  load()
}

/** 列表页进度：有进行中批次时 10 秒刷新一次（M8-AC1 口径） */
let timer = null
onBeforeUnmount(() => clearInterval(timer))

onMounted(async () => {
  // 健康检查拿发送模式：拿不到就不显示横幅，不阻塞页面
  try {
    const h = await api.health()
    const mode = h.mailMode || h.mode
    simulated.value = mode === 'simulated' || h.mailMode === null
    mailConfigError.value = h.mailConfigError || ''
  } catch (e) { /* 忽略 */ }

  try {
    segDefs.value = await api.listSegments()
  } catch (e) { /* 拦截器已提示 */ }

  await load()

  timer = setInterval(async () => {
    if (!rows.value.some(r => isRunning(r.status))) return
    try {
      const r = await api.listCampaigns({
        kw: filters.kw || undefined,
        type: filters.type,
        status: filters.status,
        page: filters.page,
        size: filters.size
      })
      rows.value = r.rows || []
      total.value = r.total || 0
    } catch (e) { /* 静默 */ }
  }, 10000)
})
</script>

<style scoped>
.filter-bar { display: flex; align-items: center; gap: 14px; flex-wrap: wrap; }
.filter-item { display: flex; align-items: center; gap: 7px; }
.filter-item label { font-size: 13px; color: #6b7a90; white-space: nowrap; }
.pager { display: flex; justify-content: space-between; align-items: center; margin-top: 16px; }
.mode-banner { margin-bottom: 14px; }
.mode-additional { font-size: 12.5px; margin-top: 4px; }
.sim-tag {
  display: inline-block; font-size: 11.5px; white-space: nowrap;
  color: #a0713a; background: #fef3e0; padding: 1px 7px; border-radius: 10px;
}
/* 状态与模式标签同一行，避免纵向堆叠把行高撑起来 */
.status-cell { display: inline-flex; align-items: center; gap: 6px; flex-wrap: nowrap; }
/* 分类名可能很长，限制两行避免把整行撑高 */
.seg-cell {
  font-size: 12.5px; line-height: 1.6;
  display: -webkit-box; -webkit-line-clamp: 1; -webkit-box-orient: vertical;
  overflow: hidden; text-overflow: ellipsis; word-break: break-all;
}

/* 窄屏：筛选条件竖排，输入框占满，避免被挤成一条缝 */
@media (max-width: 900px) {
  .filter-bar { flex-direction: column; align-items: stretch; gap: 10px; }
  .filter-item { justify-content: space-between; }
  .filter-item label { flex-shrink: 0; }
  .filter-item .el-input, .filter-item .el-select { flex: 1; min-width: 0; }
  .pager { flex-direction: column; gap: 10px; align-items: stretch; }
}
</style>
