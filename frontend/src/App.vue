<template>
  <div class="app-shell">
    <aside class="app-sidebar">
      <div class="side-logo">
        <div class="side-logo-badge">M</div>
        <span>Milly 运营后台</span>
      </div>
      <div class="side-item" :class="{ active: $route.name === 'campaign-list' }" @click="$router.push('/campaigns')">
        <el-icon><Message /></el-icon> 推广邮件管理
      </div>
      <div class="side-item" :class="{ active: $route.name === 'segment-manage' }" @click="$router.push('/segments')">
        <el-icon><User /></el-icon> 用户分类管理
      </div>
      <div class="side-item" @click="$router.push('/editor')">
        <el-icon><EditPen /></el-icon> ＋新建群发任务
      </div>
    </aside>
    <main class="app-main">
      <router-view />
    </main>
  </div>
</template>

<script setup>
</script>