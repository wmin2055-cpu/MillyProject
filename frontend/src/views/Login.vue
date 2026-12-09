<template>
  <div class="login-wrap">
    <div class="login-card">
      <div class="login-brand">
        <div class="brand-badge">M</div>
        <div>
          <div class="brand-title">Milly 运营后台</div>
          <div class="brand-sub">推广邮件管理模块</div>
        </div>
      </div>

      <el-form ref="formRef" :model="form" :rules="rules" label-position="top" @submit.prevent="submit">
        <el-form-item label="账号" prop="username">
          <el-input v-model="form.username" size="large" placeholder="请输入账号"
                    autocomplete="username" :prefix-icon="User" @keyup.enter="submit" />
        </el-form-item>
        <el-form-item label="密码" prop="password">
          <el-input v-model="form.password" size="large" type="password" show-password
                    placeholder="请输入密码" autocomplete="current-password"
                    :prefix-icon="Lock" @keyup.enter="submit" />
        </el-form-item>

        <el-alert v-if="errorMsg" type="error" :closable="false" class="login-err">
          {{ errorMsg }}
        </el-alert>

        <el-button type="primary" size="large" style="width:100%;margin-top:6px"
                   :loading="loading" @click="submit">
          登录
        </el-button>
      </el-form>

      <div class="login-foot">
        账号由管理员分配；忘记密码请联系管理员重置，连续 5 次输错将锁定 10 分钟。
      </div>
    </div>
  </div>
</template>

<script setup>
import { ref, reactive, onMounted } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { User, Lock } from '@element-plus/icons-vue'
import { useAuthStore } from '../stores/auth'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()

const formRef = ref(null)
const form = reactive({ username: '', password: '' })
const rules = {
  username: [{ required: true, message: '请输入账号', trigger: 'blur' }],
  password: [{ required: true, message: '请输入密码', trigger: 'blur' }]
}
const loading = ref(false)
const errorMsg = ref('')

onMounted(() => {
  // 从登录页跳过来时带上的来源路径
  errorMsg.value = ''
})

async function submit() {
  errorMsg.value = ''
  const ok = await formRef.value?.validate().catch(() => false)
  if (!ok) return

  loading.value = true
  try {
    await auth.login(form.username.trim(), form.password)
    // 来源路径优先取 query（兼容旧链接），其次取路由守卫写入的 sessionStorage
    let redirect = ''
    try {
      const saved = sessionStorage.getItem('mailops_after_login')
      if (saved) {
        sessionStorage.removeItem('mailops_after_login')
        redirect = saved
      }
    } catch (e) { /* 隐私模式禁用 storage 时忽略 */ }
    if (!redirect && typeof route.query.redirect === 'string' && route.query.redirect.startsWith('/')) {
      redirect = route.query.redirect
    }
    if (!redirect || redirect.startsWith('/login') || redirect.startsWith('/403')) redirect = '/campaigns'
    router.replace(redirect)
  } catch (e) {
    // 后端统一文案"账号或密码错误"，不暴露账号是否存在（需求 4.1 异常分支）
    const data = e.response?.data || {}
    errorMsg.value = data.message || '账号或密码错误'
  } finally {
    loading.value = false
  }
}
</script>

<style scoped>
.login-wrap {
  min-height: 100vh; display: flex; align-items: center; justify-content: center;
  background: linear-gradient(135deg, #16233a 0%, #1f3355 55%, #22304a 100%);
  padding: 24px;
}
.login-card {
  width: 380px; background: #fff; border-radius: 14px; padding: 30px 30px 22px;
  box-shadow: 0 18px 50px rgba(6, 16, 34, .35);
}
.login-brand { display: flex; align-items: center; gap: 12px; margin-bottom: 22px; }
.brand-badge {
  width: 42px; height: 42px; border-radius: 11px;
  background: linear-gradient(135deg, #5b8def, #8b5cf6); color: #fff;
  display: flex; align-items: center; justify-content: center;
  font-size: 19px; font-weight: 700;
}
.brand-title { font-size: 16.5px; font-weight: 700; color: #16233a; }
.brand-sub { font-size: 12.5px; color: #8b9bb0; margin-top: 2px; }
.login-err { margin-bottom: 12px; }
.login-foot {
  margin-top: 16px; font-size: 12px; color: #8b9bb0; line-height: 1.7;
  border-top: 1px solid #eef1f6; padding-top: 12px;
}
</style>
