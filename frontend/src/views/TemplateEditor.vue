<template>
  <div>
    <div class="page-card" style="margin-bottom:14px;display:flex;align-items:center;gap:12px">
      <el-button link @click="$router.push('/campaigns')">
        <el-icon><ArrowLeft /></el-icon> 返回列表
      </el-button>
      <span style="font-size:17px;font-weight:600">
        {{ templateId ? '编辑邮件模板' : '新建群发任务' }}
      </span>
      <span v-if="code" style="color:#8b9bb0;font-size:12.5px">编码 {{ code }}</span>
      <div style="flex:1"></div>
      <el-button @click="$router.push('/campaigns')">取消</el-button>
      <el-button v-if="canEdit" @click="saveDraft" :loading="saving">保存草稿</el-button>
      <el-button v-if="canEdit" type="primary" @click="goSend" :loading="saving">保存并去群发</el-button>
    </div>

    <!-- 模拟发送模式提示：提交前就说清不会真发（技术方案 3.4） -->
    <el-alert v-if="simulated" type="warning" :closable="false" class="sim-banner" show-icon>
      <template #title>
        <b>当前为模拟发送模式</b>：提交群发后不会真实投递，结果仅为模拟数据。
      </template>
    </el-alert>

    <div class="editor-grid">
      <!-- 左：配置区 -->
      <div class="editor-left">
        <!-- 基础信息 -->
        <div class="page-card" style="margin-bottom:12px">
          <div class="section-head">基本信息</div>
          <el-form label-width="94px" label-position="left" size="default">
            <el-form-item label="邮件名称" required>
              <el-input v-model="form.name" placeholder="仅后台展示，不进邮件正文" />
            </el-form-item>
            <el-form-item label="邮件类型">
              <el-select v-model="form.type" style="width:100%">
                <el-option v-for="t in TYPES" :key="t" :value="t" :label="t" />
              </el-select>
            </el-form-item>
            <el-form-item label="邮件主题">
              <el-input v-model="form.subject" placeholder="收件箱列表展示的 Subject，不进正文" />
            </el-form-item>
            <el-form-item label="发件人名称">
              <el-input v-model="form.sender" />
            </el-form-item>
            <el-form-item label="发件人邮箱">
              <div class="sender-preview">
                <el-icon><Promotion /></el-icon>
                <span>实际投递使用：<b>{{ senderAddress }}</b></span>
                <span class="sender-hint">（由服务器发信配置决定，批次提交后按此地址发出）</span>
              </div>
            </el-form-item>
            <el-form-item label="启用状态">
              <el-switch v-model="form.enabled" />
            </el-form-item>
          </el-form>
        </div>

        <!-- 模块编排 -->
        <div class="page-card">
          <div class="section-head">
            内容编排
            <span class="hint">模块只能在品牌头部之后、页脚之前</span>
          </div>

          <div class="block-list" ref="listRef">
            <div v-for="(b, i) in blocks" :key="b.id" class="block-item"
                 :class="{ disabled: !b.on, pinned: isPinned(b) }">
              <div class="block-head">
                <span class="drag-handle" v-if="!isPinned(b)">⠿</span>
                <span class="block-title">
                  {{ BLOCK_LABEL[b.type] }}
                  <span v-if="isPinned(b)" class="pin-tag">预置</span>
                </span>
                <div style="flex:1"></div>
                <el-switch v-model="b.on" size="small" />
                <el-button v-if="!isPinned(b)" link type="danger" size="small"
                           @click="removeBlock(i)">删除</el-button>
              </div>

              <div class="block-body" v-show="b.on">
                <!-- 品牌头部 -->
                <template v-if="b.type === 'brand'">
                  <el-input v-model="b.brandName" placeholder="品牌名 / Logo 文字" size="small" style="margin-bottom:8px" />
                  <el-input v-model="b.title" placeholder="主标题" size="small" style="margin-bottom:8px" />
                  <el-input v-model="b.subtitle" placeholder="副标题 / 标签行" size="small" />
                </template>

                <!-- 文案模块 -->
                <template v-else-if="b.type === 'text'">
                  <el-input v-model="b.content" type="textarea" :rows="3" placeholder="文案内容" size="small" style="margin-bottom:8px" />
                  <div class="row-2">
                    <el-select v-model="b.align" size="small">
                      <el-option value="left" label="左对齐" />
                      <el-option value="center" label="居中" />
                      <el-option value="right" label="右对齐" />
                    </el-select>
                    <el-input-number v-model="b.fontSize" :min="12" :max="24" size="small" controls-position="right" />
                  </div>
                  <div class="row-2" style="margin-top:8px">
                    <el-input v-model="b.ctaText" placeholder="按钮文案（留空不显示）" size="small" />
                    <el-input v-model="b.ctaUrl" placeholder="跳转链接" size="small" />
                  </div>
                </template>

                <!-- 图文模块 -->
                <template v-else-if="b.type === 'media'">
                  <el-select v-model="b.layout" size="small" style="width:100%;margin-bottom:8px">
                    <el-option value="single" label="单图" />
                    <el-option value="double" label="左右双图" />
                  </el-select>

                  <!-- 图片上传：这里是运营唯一能放图的地方 -->
                  <div class="img-slot" v-for="slot in (b.layout === 'double' ? [1, 2] : [1])" :key="slot">
                    <div class="img-slot-label">
                      {{ b.layout === 'double' ? (slot === 1 ? '左图' : '右图') : '图片' }}
                    </div>
                    <div v-if="imgOf(b, slot)" class="img-preview">
                      <img :src="imgOf(b, slot)" alt="" />
                      <div class="img-actions">
                        <el-button link type="primary" size="small" @click="pickImage(b, slot)">更换</el-button>
                        <el-button link type="danger" size="small" @click="clearImage(b, slot)">移除</el-button>
                      </div>
                    </div>
                    <div v-else class="img-empty">
                      <el-button size="small" :loading="uploading === slotKey(b, slot)"
                                 @click="pickImage(b, slot)">＋ 上传图片</el-button>
                      <span class="img-hint">PNG / JPG / GIF / WebP，单张 ≤ 5MB</span>
                    </div>
                    <input type="file" accept="image/png,image/jpeg,image/gif,image/webp"
                           style="display:none" :ref="el => setFileRef(b.id, slot, el)"
                           @change="e => onFileChange(b, slot, e)" />
                  </div>

                  <el-input v-model="b.altText" placeholder="图片说明（图片加载失败时显示，建议填写）"
                            size="small" style="margin:8px 0" />
                  <el-input v-model="b.caption" placeholder="素材说明 / 图注" size="small" style="margin-bottom:8px" />
                  <el-input v-model="b.link" placeholder="超链接跳转地址" size="small" style="margin-bottom:8px" />
                  <el-input v-model="b.btnText" placeholder="按钮文案（留空不显示）" size="small" />
                </template>

                <!-- 长文引用 -->
                <template v-else-if="b.type === 'article'">
                  <el-input v-model="b.eyebrow" placeholder="眉题（小字标签）" size="small" style="margin-bottom:8px" />
                  <el-input v-model="b.headline" placeholder="衬线大标题" size="small" style="margin-bottom:8px" />
                  <el-input v-model="b.lead" type="textarea" :rows="2" placeholder="引导段落" size="small" style="margin-bottom:8px" />
                  <el-input v-model="b.body" type="textarea" :rows="3" placeholder="正文段落" size="small" />
                </template>

                <!-- 导流按钮 -->
                <template v-else-if="b.type === 'promo'">
                  <el-input v-model="b.title" placeholder="板块标题" size="small" style="margin-bottom:8px" />
                  <div v-for="(l, li) in b.links" :key="li" class="row-2" style="margin-bottom:6px">
                    <el-input v-model="l.text" placeholder="按钮文案" size="small" />
                    <el-input v-model="l.url" placeholder="跳转链接" size="small" />
                  </div>
                  <el-button link type="primary" size="small" @click="b.links.push({text:'',url:''})">＋添加按钮</el-button>
                </template>

                <!-- 社群入口 -->
                <template v-else-if="b.type === 'community'">
                  <el-input v-model="b.lead" placeholder="引导文案" size="small" style="margin-bottom:8px" />
                  <el-input v-model="b.name" placeholder="社群名称 / 按钮文案" size="small" style="margin-bottom:8px" />
                  <el-input v-model="b.url" placeholder="社群跳转链接" size="small" />
                </template>

                <!-- 页脚 -->
                <template v-else-if="b.type === 'footer'">
                  <el-input v-model="b.copyright" placeholder="版权文案" size="small" style="margin-bottom:8px" />
                  <el-input v-model="b.unsubscribeText" placeholder="退订说明" size="small" style="margin-bottom:8px" />
                  <el-input v-model="b.privacyUrl" placeholder="隐私协议链接" size="small" />
                </template>
              </div>
            </div>
          </div>

          <div class="add-block">
            <span style="font-size:13px;color:#6b7a90">添加模块：</span>
            <el-button v-for="t in ADDABLE" :key="t" size="small" @click="addBlock(t)">
              ＋{{ BLOCK_LABEL[t] }}
            </el-button>
          </div>
        </div>
      </div>

      <!-- 右：实时预览 -->
      <div class="editor-right">
        <div class="page-card" style="padding:0;overflow:hidden">
          <div class="preview-head">
            实时预览
            <span class="prev-hint">与实发使用同一渲染器</span>
          </div>
          <div class="email-frame" style="border-radius:0;border:none">
            <div class="preview-subject">Subject：{{ form.subject || '（未填写邮件主题）' }}</div>
            <!-- F-1：预览沙箱。sandbox 最小权限（不含 allow-same-origin / allow-scripts），
                 渲染 HTML 里任何脚本都不执行，且与主站隔离为独立源 -->
            <iframe ref="iframeRef" style="height:620px" sandbox="" />
          </div>
        </div>
        <div v-if="warnings.length" class="warn-box">
          <div class="warn-title">合规提示（{{ warnings.length }}）</div>
          <div v-for="(w, i) in warnings" :key="i" class="warn-item">· {{ w }}</div>
        </div>
      </div>
    </div>
  </div>
</template>

<script setup>
import { ref, reactive, computed, onMounted, watch, nextTick, onBeforeUnmount } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import Sortable from 'sortablejs'
import { api } from '../api'
import { useAuthStore } from '../stores/auth'
import { sanitizeRenderedHtml } from '../utils/sanitize'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()

const TYPES = ['回流促活', '营销转化', '活动通知', '系统通知']
const ADDABLE = ['text', 'media', 'article', 'promo', 'community']
const BLOCK_LABEL = {
  brand: '品牌头部', text: '文案模块', article: '长文引用排版',
  media: '图文 / 媒体', promo: '导流按钮', community: '社群入口', footer: '页脚'
}

const canEdit = computed(() => auth.can('template:write'))
const simulated = ref(false)
const templateId = ref(route.params.id || null)
const code = ref('')
const saving = ref(false)
const warnings = ref([])
const iframeRef = ref(null)
const listRef = ref(null)
let sortable = null
let debounceTimer = null

const form = reactive({
  name: '', type: '营销转化', subject: '', sender: 'Milly Studio', enabled: true
})

/** 显示实际发信地址：让运营知道用哪个地址发（需求 4.2 二期新增期望） */
const senderAddress = computed(() => {
  const s = form.sender || ''
  const m = s.match(/<([^>]+)>/)
  return m ? m[1] : (s || mailFrom.value || '未配置发件人')
})
const mailFrom = ref('')

const blocks = ref([])

const isPinned = b => b.type === 'brand' || b.type === 'footer'

function newBlock(type) {
  const base = { id: type + '_' + Date.now() + Math.floor(Math.random() * 1000), type, on: true }
  switch (type) {
    case 'text': return { ...base, content: '', align: 'left', fontSize: 15, ctaText: '', ctaUrl: '' }
    case 'media': return { ...base, layout: 'single', imageUrl: '', imageUrl2: '', altText: '', caption: '', link: '', btnText: '' }
    case 'article': return { ...base, eyebrow: '', headline: '', lead: '', body: '', ctaText: '', ctaUrl: '' }
    case 'promo': return { ...base, title: '', links: [{ text: '', url: '' }] }
    case 'community': return { ...base, lead: '', name: '', url: '' }
    default: return base
  }
}

/** 新建默认骨架：仅品牌头部 + 页脚（PRD 4.2.1） */
function initSkeleton() {
  blocks.value = [
    { id: 'brand', type: 'brand', on: true, brandName: 'MILLY STUDIO', title: '', subtitle: '' },
    { id: 'footer', type: 'footer', on: true, copyright: '© 2026 Milly Studio. All rights reserved.',
      unsubscribeText: '不想再收到此类邮件？点此退订', privacyUrl: 'https://example.com/privacy' }
  ]
}

/** 新增模块必须插在品牌头部之后、页脚之前（PRD 4.2.1 第 2 条） */
function addBlock(type) {
  const footerIdx = blocks.value.findIndex(b => b.type === 'footer')
  blocks.value.splice(footerIdx, 0, newBlock(type))
  render()
}

function removeBlock(i) {
  blocks.value.splice(i, 1)
  render()
}

/** 传给后端的 blocks：按数组顺序即渲染顺序 */
function blocksPayload() {
  return blocks.value.map((b, i) => ({ ...b, order: i * 10 }))
}

// ---------- 图文模块的图片上传 ----------

const uploading = ref(null)          // 正在上传的槽位 key
const fileRefs = new Map()           // `${blockId}#${slot}` -> <input type=file>

function slotKey(b, slot) { return `${b.id}#${slot}` }
function setFileRef(blockId, slot, el) {
  const k = `${blockId}#${slot}`
  if (el) fileRefs.set(k, el)
  else fileRefs.delete(k)
}
function imgOf(b, slot) {
  return (slot === 2 ? b.imageUrl2 : b.imageUrl) || ''
}
function pickImage(b, slot) {
  fileRefs.get(slotKey(b, slot))?.click()
}
function clearImage(b, slot) {
  if (slot === 2) b.imageUrl2 = ''
  else b.imageUrl = ''
  render()
}
async function onFileChange(b, slot, e) {
  const file = e.target.files && e.target.files[0]
  e.target.value = ''                       // 允许同一文件重复选择
  if (!file) return

  // 前端先拦一道，省一次往返；后端仍会用魔数校验真实类型
  if (!/^image\/(png|jpeg|gif|webp)$/.test(file.type)) {
    ElMessage.warning('仅支持 PNG / JPG / GIF / WebP')
    return
  }
  if (file.size > 5 * 1024 * 1024) {
    ElMessage.warning('图片超过 5MB，请压缩后再上传')
    return
  }

  const k = slotKey(b, slot)
  uploading.value = k
  try {
    const r = await api.uploadAsset(file)
    if (slot === 2) b.imageUrl2 = r.url
    else b.imageUrl = r.url
    await render()
    ElMessage.success('图片已上传')
  } catch (err) {
    // 拦截器已提示后端文案（含 SVG 拒绝原因、超限原因）
  } finally {
    uploading.value = null
  }
}

async function render() {
  try {
    const r = await api.preview(blocksPayload())
    warnings.value = r.warnings || []
    await nextTick()
    if (iframeRef.value) {
      // F-1：进 iframe 前先做前端协议白名单清洗（后端渲染层另有独立拦截，两侧都要有）
      iframeRef.value.srcdoc = sanitizeRenderedHtml(r.html).html
    }
  } catch (e) { /* 拦截器已提示 */ }
}

function scheduleRender() {
  clearTimeout(debounceTimer)
  debounceTimer = setTimeout(render, 300)   // 300ms 防抖，与方案 2.2 一致
}

watch(() => blocks.value, scheduleRender, { deep: true })
watch(() => form.subject, () => {})   // subject 只影响预览头部，不触发渲染

function initSortable() {
  if (!listRef.value) return
  sortable = Sortable.create(listRef.value, {
    handle: '.drag-handle',
    animation: 150,
    filter: '.pinned',
    onMove: evt => {
      // 禁止拖到品牌头部之前、页脚之后
      const related = evt.related
      if (!related) return true
      if (related.classList.contains('pinned')) return false
      return true
    },
    onEnd: evt => {
      if (evt.oldIndex === evt.newIndex) return
      const moved = blocks.value.splice(evt.oldIndex, 1)[0]
      blocks.value.splice(evt.newIndex, 0, moved)
      // 强制修正：brand 首位、footer 末位
      blocks.value.sort((a, b) => {
        if (a.type === 'brand') return -1
        if (b.type === 'brand') return 1
        if (a.type === 'footer') return 1
        if (b.type === 'footer') return -1
        return 0
      })
      render()
    }
  })
}

async function saveDraft() {
  if (!form.name.trim()) { ElMessage.warning('请填写邮件名称'); return }
  saving.value = true
  try {
    const r = await api.saveTemplate({
      id: templateId.value, ...form, blocks: blocksPayload()
    })
    if (r.id && !templateId.value) templateId.value = r.id
    if (r.code) code.value = r.code
    ElMessage.success('已保存')
    return r
  } finally { saving.value = false }
}

async function goSend() {
  const r = await saveDraft()
  if (!r) return
  sessionStorage.setItem('mailops_editor', JSON.stringify({
    templateId: templateId.value,
    blocks: blocksPayload(),
    ...form
  }))
  router.push('/target')
}

/** 重置为“全新模板”状态：清空表单、清空模块、清空模板 id 与编码 */
function resetToBlank() {
  templateId.value = null
  code.value = ''
  warnings.value = []
  form.name = ''
  form.type = '营销转化'
  form.subject = ''
  form.sender = 'Milly Studio'
  form.enabled = true
  initSkeleton()
}

/** 载入指定模板 / “再次群发”配置；两者都没有就保持空白骨架 */
async function loadContent() {
  if (templateId.value) {
    const t = await api.getTemplate(templateId.value)
    form.name = t.name; form.type = t.type; form.subject = t.subject
    form.sender = t.sender; form.enabled = t.enabled
    code.value = t.code
    try { blocks.value = JSON.parse(t.blocks) } catch { /* 保留骨架 */ }
    await render()
    return
  }

  // 支持"再次群发"带过来的配置
  const reuse = sessionStorage.getItem('mailops_reuse')
  if (reuse) {
    try {
      const r = JSON.parse(reuse)
      form.name = r.name + '（再次群发）'
      form.type = r.type; form.subject = r.subject; form.sender = r.sender
      const b = JSON.parse(r.blocks)
      if (Array.isArray(b) && b.length) blocks.value = b
    } catch { /* 配置坏了就保持空白骨架，不能让编辑器打不开 */ }
    sessionStorage.removeItem('mailops_reuse')
    await render()
  }
}

/**
 * 完整初始化：可重复调用。
 *
 * 关键点（线上缺陷修复）：`/editor/:id?` 是同一个路由记录，从 `/editor/1`
 * 跳到 `/editor` 时 Vue Router 复用同一个组件实例，**不会重新执行 onMounted**，
 * 于是“新建群发任务”会把上一个模板的名称、编码、模块全带过来。
 * 所以既要 onMounted，也要 watch route.params.id 走同一套重置 + 载入逻辑。
 *
 * 注意顺序：先记住本次要加载的 id，再做 reset（reset 会把 templateId 清空），
 * 否则会把“编辑已有模板”误当成“新建”，打开就是空白页。
 */
async function bootstrap() {
  const wantId = route.params.id || null

  // 发送模式：用于顶部横幅（拿不到就不显示，不阻塞编辑器）
  try {
    const h = await api.health()
    simulated.value = (h.mailMode || h.mode) === 'simulated'
    mailFrom.value = h.mailFrom || h.from || ''
  } catch (e) { /* 忽略 */ }

  resetToBlank()                 // 先同步建好默认骨架，避免用户输入被异步初始化覆盖
  templateId.value = wantId      // reset 之后再把要编辑的模板 id 放回去
  await nextTick()
  initSortable()
  await render()
  await loadContent()
}

onMounted(bootstrap)

// 路由参数变化（含 /editor/1 -> /editor 这种同组件跳转）必须重新初始化
watch(() => route.params.id, async (newId, oldId) => {
  if (newId === oldId) return
  await bootstrap()
})

onBeforeUnmount(() => {
  clearTimeout(debounceTimer)
  sortable?.destroy()
  sortable = null
})
</script>

<style scoped>
.editor-grid { display: grid; grid-template-columns: minmax(520px, 1fr) 460px; gap: 14px; align-items: start; }
.editor-left { min-width: 0; }
.editor-right { position: sticky; top: 0; }
.section-head {
  font-size: 14.5px; font-weight: 600; margin-bottom: 14px;
  display: flex; align-items: center; gap: 10px;
}
.hint { font-size: 12px; color: #8b9bb0; font-weight: 400; }
.sender-preview {
  display: flex; align-items: center; gap: 6px; flex-wrap: wrap;
  font-size: 13px; color: #6b7a90;
}
.sender-preview b { color: #2f7cf6; }
.sender-hint { font-size: 12px; color: #8b9bb0; }
.sim-banner { margin-bottom: 12px; }
.block-list { display: flex; flex-direction: column; gap: 10px; }
.block-item {
  border: 1px solid #e6ebf2; border-radius: 8px; padding: 12px 14px; background: #fbfcfe;
}
.block-item.disabled { opacity: .55; background: #f6f8fa; }
.block-item.pinned { border-color: #d5e3fb; background: #f6f9ff; }
.block-head { display: flex; align-items: center; gap: 10px; }
.drag-handle { cursor: grab; color: #b0bccd; font-size: 15px; user-select: none; }
.block-title { font-size: 13.5px; font-weight: 600; }
.pin-tag {
  font-size: 11px; background: #e8f1fe; color: #2f7cf6;
  padding: 1px 7px; border-radius: 10px; margin-left: 6px; font-weight: 500;
}
.block-body { margin-top: 10px; }
.row-2 { display: grid; grid-template-columns: 1fr 1fr; gap: 8px; }
.add-block {
  margin-top: 14px; padding-top: 14px; border-top: 1px dashed #e6ebf2;
  display: flex; align-items: center; gap: 8px; flex-wrap: wrap;
}
.preview-head {
  padding: 13px 16px; border-bottom: 1px solid #e6ebf2; font-size: 14px; font-weight: 600;
  display: flex; align-items: center; gap: 10px;
}
.prev-hint { font-size: 11.5px; color: #8b9bb0; font-weight: 400; }
.warn-box {
  margin-top: 12px; background: #fffbf0; border: 1px solid #ffe4b3;
  border-radius: 8px; padding: 12px 14px;
}
.warn-title { font-size: 13px; font-weight: 600; color: #b26a00; margin-bottom: 8px; }
.warn-item { font-size: 12.5px; color: #a0713a; line-height: 1.7; }

/* 图文模块的图片位：没有上传入口时运营无法在邮件里放图 */
.img-slot { margin-bottom: 10px; }
.img-slot-label { font-size: 12px; color: #6b7a90; margin-bottom: 6px; }
.img-empty {
  border: 1px dashed #d4dbe6; border-radius: 8px; padding: 14px;
  display: flex; align-items: center; gap: 10px; flex-wrap: wrap; background: #fafbfd;
}
.img-hint { font-size: 11.5px; color: #98a6b8; }
.img-preview { position: relative; border: 1px solid #e6ebf2; border-radius: 8px; padding: 8px; background: #fafbfd; }
.img-preview img { display: block; width: 100%; max-height: 150px; object-fit: contain; border-radius: 6px; }
.img-actions { margin-top: 6px; display: flex; gap: 12px; justify-content: flex-end; }
</style>