import { defineStore } from 'pinia'
import { ref, computed } from 'vue'
import { login, adminLogin, logout as logoutApi } from '@/api/auth'

/**
 * 用户状态管理（Pinia + Composition API）
 *
 * ⚠️ 与旧版实现的差异（已按后端真实契约修正）：
 *   1. 后端登录响应 LoginVO 是**平铺结构**（accessToken / nickname / role ...），
 *      没有旧版代码假设的 `data.userInfo` 嵌套对象 —— 旧代码会把 userInfo 存成 undefined。
 *   2. 后端 `role` 是**数字码**（运营端 1~4，C 端为 null），不是字符串 'admin'。
 *      因此 `isAdmin` 改为按「账号类型 userType」判断，不再比较 role === 'admin'。
 *   3. C 端与运营端是两个登录入口（/auth/login 与 /admin/auth/login），
 *      分开存 userType，路由守卫据此区分前台/后台。
 */
export const useUserStore = defineStore('user', () => {
  // ========== State ==========
  const token = ref(localStorage.getItem('token') || '')
  const userInfo = ref(JSON.parse(localStorage.getItem('userInfo') || 'null'))

  // ========== Getters ==========
  const isLoggedIn = computed(() => !!token.value)
  /** 运营后台权限：只有运营端账号（userType='ops'）能进 */
  const isAdmin = computed(() => userInfo.value?.userType === 'ops')
  const displayName = computed(
    () => userInfo.value?.nickname || userInfo.value?.realName || userInfo.value?.mobileMasked || '用户'
  )

  // ========== 内部工具 ==========
  /** 把后端 LoginVO 归一化成前端统一的 userInfo 结构 */
  function normalizeLoginVO(data, userType) {
    if (!data?.accessToken) {
      throw new Error('登录响应缺少 accessToken')
    }
    return {
      userId: data.userId,
      nickname: data.nickname,
      mobileMasked: data.mobileMasked,
      realName: data.realName,
      // 运营端 role 为 1~4，C 端为 null
      role: data.role,
      userType,
      firstLogin: data.firstLogin
    }
  }

  function persist(accessToken, info) {
    token.value = accessToken
    userInfo.value = info
    localStorage.setItem('token', accessToken)
    localStorage.setItem('userInfo', JSON.stringify(info))
  }

  // ========== Actions ==========

  /**
   * C 端登录（手机号 + 验证码，首次登录自动注册）。
   * @param {{mobile: string, verifyCode: string}} credentials
   */
  async function doLogin(credentials) {
    const data = await login(credentials)
    const info = normalizeLoginVO(data, 'client')
    persist(data.accessToken, info)
    return info
  }

  /**
   * 运营端登录（用户名 + 密码）。
   * @param {{username: string, password: string}} credentials
   */
  async function doAdminLogin(credentials) {
    const data = await adminLogin(credentials)
    const info = normalizeLoginVO(data, 'ops')
    persist(data.accessToken, info)
    return info
  }

  /**
   * 退出登录。
   * ⚠️ 顺序很重要：必须先调后端（带上 Authorization 头做 jti 黑名单），
   *    再清本地 token；否则请求拦截器读不到 token，后端无法拉黑。
   */
  async function logout() {
    if (token.value) {
      try {
        await logoutApi()
      } catch {
        // 后端拉黑失败不阻塞前端登出（token 到期后自然失效）
      }
    }
    token.value = ''
    userInfo.value = null
    localStorage.removeItem('token')
    localStorage.removeItem('userInfo')
  }

  /**
   * 仅清理本地登录态，**不调用后端**。
   * <p>专供 axios 响应拦截器在收到 401 时调用：
   * 若那里也去调 `logout()` → 又会发一次带失效 token 的请求 → 再收到 401 → 无限递归。</p>
   */
  function clearLocal() {
    token.value = ''
    userInfo.value = null
    localStorage.removeItem('token')
    localStorage.removeItem('userInfo')
  }

  return {
    token,
    userInfo,
    isLoggedIn,
    isAdmin,
    displayName,
    doLogin,
    doAdminLogin,
    logout,
    clearLocal
  }
})