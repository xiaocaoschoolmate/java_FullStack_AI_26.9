<template>
  <div class="login-page">
    <el-card class="login-card">
      <template #header>
        <div class="login-header">
          <el-icon size="32" color="#409EFF"><Calendar /></el-icon>
          <h2>智预约</h2>
          <p>AI 智能预约平台</p>
        </div>
      </template>

      <el-tabs v-model="activeTab">
        <!-- ==================== C 端：手机号 + 验证码 ==================== -->
        <el-tab-pane label="用户登录" name="client">
          <el-form :model="clientForm" :rules="clientRules" ref="clientFormRef" @keyup.enter="handleClientLogin">
            <el-form-item prop="mobile">
              <el-input v-model="clientForm.mobile" placeholder="手机号" :prefix-icon="Iphone" size="large" maxlength="11" />
            </el-form-item>
            <el-form-item prop="verifyCode">
              <div class="code-row">
                <el-input v-model="clientForm.verifyCode" placeholder="验证码" :prefix-icon="Key" size="large" maxlength="8" />
                <el-button size="large" :disabled="countdown > 0" :loading="sendingCode" @click="handleSendCode">
                  {{ countdown > 0 ? `${countdown}s` : '获取验证码' }}
                </el-button>
              </div>
            </el-form-item>
            <el-form-item>
              <el-button type="primary" size="large" style="width:100%" :loading="loading" @click="handleClientLogin">
                登录 / 注册
              </el-button>
            </el-form-item>
            <div class="login-tips">
              <span>首次登录自动注册</span>
              <span>验证码见后端日志（本地 mock 短信）</span>
            </div>
          </el-form>
        </el-tab-pane>

        <!-- ==================== B 端：用户名 + 密码 ==================== -->
        <el-tab-pane label="运营登录" name="ops">
          <el-form :model="opsForm" :rules="opsRules" ref="opsFormRef" @keyup.enter="handleOpsLogin">
            <el-form-item prop="username">
              <el-input v-model="opsForm.username" placeholder="运营账号" :prefix-icon="User" size="large" />
            </el-form-item>
            <el-form-item prop="password">
              <el-input v-model="opsForm.password" type="password" placeholder="密码" :prefix-icon="Lock" size="large" show-password />
            </el-form-item>
            <el-form-item>
              <el-button type="primary" size="large" style="width:100%" :loading="loading" @click="handleOpsLogin">
                登录管理后台
              </el-button>
            </el-form-item>
            <div class="login-tips">
              <span>初始账号：admin / admin123456</span>
            </div>
          </el-form>
        </el-tab-pane>
      </el-tabs>
    </el-card>
  </div>
</template>

<script setup>
import { ref, reactive, onUnmounted } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { User, Lock, Calendar, Iphone, Key } from '@element-plus/icons-vue'
import { useUserStore } from '@/stores/user'
import { sendVerifyCode } from '@/api/auth'

const route = useRoute()
const router = useRouter()
const userStore = useUserStore()

const activeTab = ref('client')
const loading = ref(false)
const sendingCode = ref(false)
const countdown = ref(0)
let countdownTimer = null

// ---------- C 端 ----------
const clientFormRef = ref(null)
const clientForm = reactive({ mobile: '', verifyCode: '' })

const clientRules = {
  mobile: [
    { required: true, message: '请输入手机号', trigger: 'blur' },
    { pattern: /^1[3-9]\d{9}$/, message: '手机号格式不正确', trigger: 'blur' }
  ],
  verifyCode: [
    { required: true, message: '请输入验证码', trigger: 'blur' },
    { pattern: /^\d{4,8}$/, message: '验证码只能是 4~8 位数字', trigger: 'blur' }
  ]
}

async function handleSendCode() {
  const valid = await clientFormRef.value?.validateField('mobile').catch(() => false)
  if (valid === false) return

  sendingCode.value = true
  try {
    await sendVerifyCode(clientForm.mobile)
    ElMessage.success('验证码已发送（本地 mock 模式请查看后端日志）')
    startCountdown()
  } catch (e) {
    ElMessage.error(e.message || '验证码发送失败')
  } finally {
    sendingCode.value = false
  }
}

function startCountdown() {
  countdown.value = 60
  countdownTimer = setInterval(() => {
    countdown.value--
    if (countdown.value <= 0) {
      clearInterval(countdownTimer)
      countdownTimer = null
    }
  }, 1000)
}

async function handleClientLogin() {
  const valid = await clientFormRef.value?.validate().catch(() => false)
  if (!valid) return
  await submit(() => userStore.doLogin({ mobile: clientForm.mobile, verifyCode: clientForm.verifyCode }))
}

// ---------- B 端 ----------
const opsFormRef = ref(null)
const opsForm = reactive({ username: '', password: '' })

const opsRules = {
  username: [{ required: true, message: '请输入运营账号', trigger: 'blur' }],
  password: [{ required: true, message: '请输入密码', trigger: 'blur' }]
}

async function handleOpsLogin() {
  const valid = await opsFormRef.value?.validate().catch(() => false)
  if (!valid) return
  await submit(() => userStore.doAdminLogin({ username: opsForm.username, password: opsForm.password }), '/admin/dashboard')
}

// ---------- 公共提交 ----------
async function submit(action, defaultRedirect) {
  loading.value = true
  try {
    const info = await action()
    ElMessage.success(info?.firstLogin ? '欢迎，首次登录已自动注册' : '登录成功')
    const redirect = route.query.redirect || defaultRedirect || '/sessions'
    router.push(redirect)
  } catch (e) {
    ElMessage.error(e.message || '登录失败')
  } finally {
    loading.value = false
  }
}

onUnmounted(() => {
  if (countdownTimer) clearInterval(countdownTimer)
})
</script>

<style scoped lang="scss">
.login-page {
  min-height: 100vh; display: flex; align-items: center; justify-content: center;
  background: linear-gradient(135deg, #667eea 0%, #764ba2 100%);
  .login-card {
    width: 420px; border-radius: 16px;
    .login-header {
      text-align: center;
      h2 { margin: 8px 0 4px; font-size: 24px; }
      p { color: #909399; font-size: 14px; }
    }
    .code-row {
      display: flex; gap: 8px; width: 100%;
      :deep(.el-input) { flex: 1; }
    }
    .login-tips {
      display: flex; flex-direction: column; gap: 2px;
      font-size: 12px; color: #909399; margin-top: 8px;
    }
  }
}
</style>