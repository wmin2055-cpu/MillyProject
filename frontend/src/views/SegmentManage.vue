<template>
  <div>
    <div class="page-card" style="margin-bottom:14px">
      <div style="display:flex;align-items:center;gap:12px">
        <el-icon><InfoFilled /></el-icon>
        <span style="font-size:13px;color:#6b7a90;line-height:1.7">
          分类由系统预置，<b>不可新增或删除</b>，仅可调整各分类的筛选条件阈值；保存后群发用户选择页同步生效。
          <b v-if="!auth.can('segment:manage')" style="color:#f79009">当前账号为只读，无法保存修改。</b>
        </span>
      </div>
    </div>

    <div class="page-card">
      <el-alert v-if="errors.length" type="error" :closable="false" style="margin-bottom:16px">
        <div v-for="(e, i) in errors" :key="i" style="line-height:1.8">· {{ e }}</div>
      </el-alert>
      <el-alert v-if="savedMsg" type="success" :closable="false" style="margin-bottom:16px">
        {{ savedMsg }}
      </el-alert>

      <div v-for="dim in dims" :key="dim" class="dim-group">
        <div class="dim-title">{{ dim }}</div>
        <el-table :data="itemsByDim(dim)" style="width:100%" :header-cell-style="{background:'#f7f9fc'}">
          <el-table-column prop="name" label="分类名称" width="180">
            <template #default="{ row }">
              <span style="font-weight:600">{{ row.name }}</span>
            </template>
          </el-table-column>
          <el-table-column label="条件类型" width="110">
            <template #default="{ row }">
              <span class="op-tag">{{ opLabel(row.op) }}</span>
            </template>
          </el-table-column>
          <el-table-column label="筛选条件阈值" min-width="320">
            <template #default="{ row }">
              <div v-if="row.op === 'fixed'" style="color:#8b9bb0;font-size:13px">
                累计付费金额 = 0（条件固定不可调）
              </div>
              <div v-else style="display:flex;align-items:center;gap:8px">
                <span style="font-size:13px;color:#6b7a90">{{ row.unit === '积分' ? '积分' : '天数' }}</span>
                <el-input-number v-model="row.min_val" :min="0" :controls="false"
                                 style="width:96px" size="small" :disabled="!canEdit" />
                <span v-if="row.op === 'range'" style="color:#8b9bb0">～</span>
                <el-input-number v-if="row.op === 'range'" v-model="row.max_val" :min="0" :controls="false"
                                 style="width:96px" size="small" :disabled="!canEdit" />
                <span v-else style="color:#8b9bb0">及以上</span>
              </div>
            </template>
          </el-table-column>
          <el-table-column label="条件说明" min-width="240">
            <template #default="{ row }">
              <span :style="condInvalid(row) ? 'color:#f04438' : 'color:#34a853'">
                {{ condText(row) }}
              </span>
            </template>
          </el-table-column>
          <el-table-column label="人数" width="130" align="right">
            <template #default="{ row }">
              <span style="font-weight:600">{{ (row.cnt || 0).toLocaleString('zh-CN') }}</span>
              <span v-if="row.recomputing" class="recalc-tag">重算中</span>
            </template>
          </el-table-column>
          <el-table-column prop="updated" label="更新时间" width="120" />
        </el-table>
      </div>

      <div class="action-bar">
        <el-button @click="reset" :loading="resetting" :disabled="!canEdit">恢复默认阈值</el-button>
        <el-button type="primary" @click="save" :loading="saving" :disabled="!canEdit">保存阈值</el-button>
      </div>
    </div>
  </div>
</template>

<script setup>
import { ref, computed, onMounted } from 'vue'
import { ElMessage } from 'element-plus'
import { api } from '../api'
import { useAuthStore } from '../stores/auth'

const auth = useAuthStore()
const items = ref([])
const errors = ref([])
const savedMsg = ref('')
const saving = ref(false)
const resetting = ref(false)
const dims = ['积分剩余量', '最近登录时间', '付费状态']

/** 阈值维护是管理员专属（方案 5.3）；运营与只读看不到/不能用保存按钮 */
const canEdit = computed(() => auth.can('segment:manage'))

const itemsByDim = d => items.value.filter(i => i.dim === d)
const opLabel = op => ({ gte: '单阈值 ≥', range: '区间', fixed: '固定条件' }[op] || op)

function condText(row) {
  if (row.op === 'fixed') return '累计付费金额 = 0'
  const unit = row.unit === '积分' ? '积分' : '天'
  const pre = row.unit === '积分' ? '剩余积分' : '未登录时长'
  if (row.op === 'gte') return `${pre} ≥ ${row.min_val ?? '?'} ${unit}`
  return `${pre} ${row.min_val ?? '?'} ~ ${row.max_val ?? '?'} ${unit}`
}

function condInvalid(row) {
  if (row.op !== 'range') return false
  if (row.min_val == null || row.max_val == null) return true
  return row.max_val < row.min_val
}

async function load() {
  // 只读账号（segment:read 但无 segment:manage）不能用 /segments/manage（403）。
  // 用只读接口拼出同样的表格结构，保证"能看不能改"。
  if (canEdit.value) {
    items.value = await api.listSegmentsManage()
    return
  }
  const [defs, stats] = await Promise.all([api.listSegments(), api.segmentStats()])
  const cntById = Object.fromEntries((stats || []).map(s => [s.segment_id, s.cnt]))
  items.value = (defs || []).map(d => ({
    ...d,
    cnt: cntById[d.id] ?? 0,
    updated: ''
  }))
}
async function save() {
  errors.value = []
  savedMsg.value = ''
  saving.value = true
  try {
    const r = await api.saveSegments(items.value.map(i => ({
      id: i.id, name: i.name, dim: i.dim, op: i.op,
      min_val: i.min_val, max_val: i.max_val
    })))
    if (!r.saved) {
      errors.value = r.errors || ['保存失败']
      ElMessage.error('校验未通过，请修正后重试')
      return
    }
    savedMsg.value = r.message || '阈值已保存，人数将异步重算'
    ElMessage.success('保存成功')
    await load()
  } catch (e) {
    /* 拦截器已提示（403 等） */
  } finally { saving.value = false }
}
async function reset() {
  resetting.value = true
  try {
    await api.resetSegments()
    ElMessage.success('已恢复默认阈值')
    errors.value = []; savedMsg.value = ''
    await load()
  } catch (e) { /* 拦截器已提示 */ } finally { resetting.value = false }
}

onMounted(load)
</script>

<style scoped>
.dim-group { margin-bottom: 22px; }
.dim-title {
  font-size: 13.5px; font-weight: 600; color: #1f2d3d; margin-bottom: 10px;
  padding-left: 10px; border-left: 3px solid #2f7cf6;
}
.op-tag {
  font-size: 12px; background: #eef1f5; color: #6b7a90;
  padding: 2px 9px; border-radius: 12px;
}
.recalc-tag {
  margin-left: 6px; font-size: 11.5px; color: #2f7cf6;
  background: #e8f1fe; padding: 1px 7px; border-radius: 10px;
}
.action-bar {
  display: flex; justify-content: flex-end; gap: 10px;
  padding-top: 18px; border-top: 1px solid #e6ebf2; margin-top: 8px;
}
</style>
