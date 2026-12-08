<template>
  <div>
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
            <el-option v-for="s in STATUSES" :key="s" :label="s" :value="s" />
          </el-select>
        </div>
        <el-button type="primary" @click="reload">查询</el-button>
        <el-button @click="resetFilters">重置</el-button>
        <div style="flex:1"></div>
        <el-button type="primary" @click="$router.push('/editor')">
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
        <el-table-column prop="subject" label="邮件主题" min-width="220" show-overflow-tooltip />
        <el-table-column label="目标用户分类" min-width="180">
          <template #default="{ row }">
            <div style="font-size:12.5px">{{ segNames(row.segments) }}</div>
            <div v-if="pickedCount(row.picked_users) > 0" style="color:#e12ce0;font-size:12px;margin-top:2px">
              单独选择 {{ pickedCount(row.picked_users) }} 人
            </div>
          </template>
        </el-table-column>
        <el-table-column label="收件人" width="140" align="right">
          <template #default="{ row }">
            <div style="font-weight:600">{{ fmt(row.total) }}</div>
            <div style="font-size:12px;color:#8b9bb0">
              成功 {{ fmt(row.ok_cnt) }}・失败 {{ fmt(row.fail_cnt) }}
            </div>
          </template>
        </el-table-column>
        <el-table-column label="发送状态" width="120">
          <template #default="{ row }">
            <span class="status-tag" :class="'s-' + uiStatus(row.status)">{{ uiStatus(row.status) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="发送时间" width="150">
          <template #default="{ row }">
            <span :style="row.schedule_type === 'scheduled' ? 'color:#f79009' : ''">
              {{ row.send_time }}<span v-if="row.schedule_type === 'scheduled'">（计划）</span>
            </span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="180" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click="$router.push('/detail/' + row.batch_no)">预览</el-button>
            <el-button link type="primary" size="small" @click="resend(row)">再次群发</el-button>
            <el-button link type="danger" size="small" @click="remove(row)">删除</el-button>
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
import { ref, reactive, onMounted } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { api } from '../api'

const router = useRouter()
const TYPES = ['全部', '回流促活', '营销转化', '活动通知', '系统通知']
const STATUSES = ['全部', '已发送', '发送中', '定时待发送', '发送失败']

const filters = reactive({ kw: '', type: '全部', status: '全部', page: 1, size: 20 })
const rows = ref([])
const total = ref(0)
const loading = ref(false)
const segDefs = ref([])

const fmt = n => (n ?? 0).toLocaleString()
const uiStatus = s => ({
  sent: '已发送', partial: '已发送', sending: '发送中',
  paused: '发送中', scheduled: '定时待发送', failed: '发送失败'
}[s] || s)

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
    rows.value = r.rows
    total.value = r.total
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

onMounted(async () => {
  segDefs.value = await api.listSegments()
  load()
})
</script>

<style scoped>
.filter-bar { display: flex; align-items: center; gap: 14px; flex-wrap: wrap; }
.filter-item { display: flex; align-items: center; gap: 7px; }
.filter-item label { font-size: 13px; color: #6b7a90; white-space: nowrap; }
.pager { display: flex; justify-content: space-between; align-items: center; margin-top: 16px; }
</style>