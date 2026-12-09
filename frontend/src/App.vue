<template>
  <!-- 登录页：不挂侧边栏，避免"先进列表再被弹回"的观感（需求 4.1） -->
  <router-view v-if="isPublic" />

  <div v-else class="app-shell">
    <aside class="app-sidebar">
      <div class="side-logo">
        <div class="side-logo-badge">M</div>
        <span>Milly 运营后台</span>
      </div>

      <div class="side-item" :class="{ active: $route.name === 'campaign-list' }"
           @click="$router.push('/campaigns')">
        <el-icon><Message /></el-icon> 推广邮件管理
      </div>

      <!-- 只读角色也能看分类，故分类入口按 segment:read 判定 -->
      <div v-if="auth.can('segment:read')" class="side-item"
           :class="{ active: $route.name === 'segment-manage' }" @click="$router.push('/segments')">
        <el-icon><User /></el-icon> 用户分类管理
      </div>

      <!-- 无 campaign:send（如只读角色）不渲染"新建群发任务"（M1-AC4） -->
      <div v-if="auth.can('campaign:send')" class="side-item" @click="$router.push('/editor')">
        <el-icon><EditPen /></el-icon> ＋新建群发任务
      </div>

      <div style="flex:1"></div>

      <!-- 当前账号与角色（需求 4.1 期望：右上角显示账号与角色） -->
      <div class="side-user">
        <div class="side-user-line">
          <el-icon><UserFilled /></el-icon>
          <span class="side-user-name">{{ auth.displayName || '未登录' }}</span>
        </div>
        <div class="side-user-meta">
          <span class="role-tag">{{ auth.roleLabel }}</span>
          <el-button link size="small" class="logout-btn" @click="doLogout">退出登录</el-button>
        </div>
      </div>
    </aside>

    <main class="app-main">
      <router-view />
    </main>
  </div>
</template>

<script setup>
import { computed } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useAuthStore } from './stores/auth'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()

// 登录页 / 403 页不包外层导航壳
const isPublic = computed(() => route.meta.public === true)

async function doLogout() {
  try {
    await ElMessageBox.confirm('确认退出登录？', '退出登录', {
      confirmButtonText: '退出', cancelButtonText: '取消', type: 'warning'
    })
  } catch {
    return
  }
  await auth.logout()
  ElMessage.success('已退出登录')
  router.replace({ name: 'login' })
}
</script>

<style scoped>
.side-user {
  margin: 8px 14px 0;
  padding: 12px 6px 4px;
  border-top: 1px solid rgba(255, 255, 255, .08);
}
.side-user-line { display: flex; align-items: center; gap: 8px; color: #fff; font-size: 13px; }
.side-user-name { font-weight: 600; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.side-user-meta { display: flex; align-items: center; gap: 8px; margin-top: 6px; padding-left: 22px; }
.role-tag {
  font-size: 11.5px; padding: 1px 8px; border-radius: 10px;
  background: rgba(255, 255, 255, .12); color: #dbe6f5;
}
.logout-btn { color: #9fb0c9; }
.logout-btn:hover { color: #fff; }
</style>
