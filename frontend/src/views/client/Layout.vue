<template>
  <el-container class="client-layout">
    <el-header class="client-header">
      <div class="header-left">
        <el-icon size="28" color="#409EFF"><Calendar /></el-icon>
        <span class="logo-text">智预约</span>
      </div>
      <div class="header-nav">
        <router-link to="/sessions" :class="{ active: $route.path.startsWith('/sessions') }">场次</router-link>
        <router-link to="/reservations" :class="{ active: $route.path === '/reservations' }">我的预约</router-link>
        <router-link to="/ai-chat" :class="{ active: $route.path === '/ai-chat' }">AI 客服</router-link>
      </div>
      <div class="header-right">
        <template v-if="userStore.isLoggedIn">
          <el-dropdown>
            <span class="user-name">{{ userStore.displayName }} <el-icon><ArrowDown /></el-icon></span>
            <template #dropdown>
              <el-dropdown-menu>
                <el-dropdown-item @click="$router.push('/reservations')">我的预约</el-dropdown-item>
                <el-dropdown-item v-if="userStore.isAdmin" @click="$router.push('/admin')">管理后台</el-dropdown-item>
                <el-dropdown-item divided @click="handleLogout">退出登录</el-dropdown-item>
              </el-dropdown-menu>
            </template>
          </el-dropdown>
        </template>
        <el-button v-else type="primary" @click="$router.push('/login')">登录</el-button>
      </div>
    </el-header>
    <el-main class="client-main">
      <router-view />
    </el-main>
    <el-footer class="client-footer">
      © 2024 智预约 - AI 智能预约平台
    </el-footer>
  </el-container>
</template>

<script setup>
import { useUserStore } from '@/stores/user'
import { useRouter } from 'vue-router'

const userStore = useUserStore()
const router = useRouter()

async function handleLogout() {
  // ⚠️ 必须 await：logout() 要先调后端把 jti 加入黑名单，再清本地 token
  await userStore.logout()
  router.push('/')
}
</script>

<style scoped lang="scss">
.client-layout { min-height: 100vh; background: #f5f7fa; }
.client-header {
  display: flex; align-items: center; justify-content: space-between;
  background: #fff; box-shadow: 0 2px 8px rgba(0,0,0,0.06); z-index: 100;
  .header-left {
    display: flex; align-items: center; gap: 8px;
    .logo-text { font-size: 22px; font-weight: 700; color: #303133; }
  }
  .header-nav {
    display: flex; gap: 32px;
    a {
      color: #606266; text-decoration: none; font-size: 15px; padding: 4px 0;
      border-bottom: 2px solid transparent; transition: all 0.3s;
      &:hover, &.active { color: #409EFF; border-bottom-color: #409EFF; }
    }
  }
  .header-right {
    .user-name { cursor: pointer; color: #606266; display: flex; align-items: center; gap: 4px; }
  }
}
.client-main { padding: 24px; max-width: 1200px; margin: 0 auto; width: 100%; }
.client-footer {
  text-align: center; color: #909399; font-size: 13px; padding: 20px;
}
</style>
