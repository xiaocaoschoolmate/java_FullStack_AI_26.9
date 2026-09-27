<template>
  <el-container class="admin-layout">
    <el-aside width="220px" class="admin-aside">
      <div class="admin-logo">
        <el-icon size="24" color="#409EFF"><Setting /></el-icon>
        <span>管理后台</span>
      </div>
      <el-menu
        :default-active="$route.path"
        router
        background-color="#304156"
        text-color="#bfcbd9"
        active-text-color="#409EFF"
      >
        <el-menu-item index="/admin/dashboard">
          <el-icon><Odometer /></el-icon>
          <span>数据看板</span>
        </el-menu-item>
        <el-menu-item index="/admin/sessions">
          <el-icon><Calendar /></el-icon>
          <span>场次管理</span>
        </el-menu-item>
        <el-menu-item index="/admin/documents">
          <el-icon><Document /></el-icon>
          <span>文档管理</span>
        </el-menu-item>
      </el-menu>
    </el-aside>
    <el-container>
      <el-header class="admin-header">
        <div class="header-left">
          <breadcrumb />
        </div>
        <div class="header-right">
          <span>{{ userStore.displayName }}</span>
          <el-button link @click="backToClient">返回前台</el-button>
          <el-button link type="danger" @click="logout">退出</el-button>
        </div>
      </el-header>
      <el-main class="admin-main">
        <router-view />
      </el-main>
    </el-container>
  </el-container>
</template>

<script setup>
import { useRouter } from 'vue-router'
import { useUserStore } from '@/stores/user'
import { Setting, Odometer, Calendar, Document } from '@element-plus/icons-vue'

const router = useRouter()
const userStore = useUserStore()

function backToClient() {
  router.push('/')
}

async function logout() {
  await userStore.logout()
  router.push('/login')
}
</script>

<style scoped lang="scss">
.admin-layout { min-height: 100vh; }
.admin-aside {
  background: #304156;
  .admin-logo {
    height: 60px; display: flex; align-items: center; justify-content: center; gap: 8px;
    color: #fff; font-size: 18px; font-weight: 600; border-bottom: 1px solid #1f2d3d;
  }
  .el-menu { border-right: none; }
}
.admin-header {
  display: flex; align-items: center; justify-content: space-between;
  background: #fff; box-shadow: 0 1px 4px rgba(0,0,0,0.08);
  .header-right {
    display: flex; align-items: center; gap: 16px;
    span { color: #606266; }
  }
}
.admin-main {
  background: #f0f2f5; padding: 20px;
}
</style>
