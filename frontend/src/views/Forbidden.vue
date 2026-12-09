<template>
  <div class="forbidden-wrap">
    <div class="page-card forbidden-card">
      <el-icon class="forbidden-icon"><Lock /></el-icon>
      <div class="forbidden-title">无访问权限</div>
      <div class="forbidden-text">
        当前账号（{{ auth.displayName }}，{{ auth.roleLabel }}）没有访问该页面的权限。<br />
        如需开通，请联系管理员调整角色。
      </div>
      <div class="forbidden-actions">
        <el-button type="primary" @click="$router.replace('/campaigns')">返回列表</el-button>
      </div>
    </div>
  </div>
</template>

<script setup>
import { Lock } from '@element-plus/icons-vue'
import { useAuthStore } from '../stores/auth'

const auth = useAuthStore()
</script>

<style scoped>
.forbidden-wrap { display: flex; justify-content: center; padding: 60px 0; }
.forbidden-card { max-width: 460px; text-align: center; padding: 40px 32px; }
.forbidden-icon { font-size: 42px; color: #b0bccd; }
.forbidden-title { font-size: 18px; font-weight: 600; color: #1f2d3d; margin-top: 14px; }
.forbidden-text { font-size: 13.5px; color: #6b7a90; line-height: 1.9; margin-top: 10px; }
.forbidden-actions { margin-top: 22px; }
</style>
