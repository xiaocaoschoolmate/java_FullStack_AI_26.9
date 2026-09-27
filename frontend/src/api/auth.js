import request from '@/utils/request'

/**
 * C 端鉴权 —— 对应后端 AuthController（/api/auth）
 *
 * ⚠️ 与旧版前端的差异（已按后端真实契约修正）：
 *   1. 后端**没有注册接口**：手机号首次登录自动注册（AuthServiceImpl.registerNewUser）。
 *      所以旧的 `register()` 已移除，不要再调用。
 *   2. 后端**没有 /auth/info**：用户信息随登录响应 LoginVO 一起返回，
 *      由 userStore 缓存到 localStorage（见 stores/user.js）。
 *   3. 登录入参是 { mobile, verifyCode }，不是 username/password。
 */

/**
 * 发送短信验证码。
 * <p>本地开发 `biz.auth.mock-sms-enabled=true`，验证码直接打印在应用日志里，不真发短信。</p>
 * @param {string} mobile 手机号
 */
export const sendVerifyCode = (mobile) => request.post('/auth/code', { mobile })

/**
 * 手机号 + 验证码登录（首次登录自动注册）。
 * @param {{mobile: string, verifyCode: string, registerSource?: number}} data
 * @returns {Promise<object>} LoginVO：accessToken / tokenType / expireIn / expireAt /
 *                            userId / nickname / mobileMasked / firstLogin / role / realName
 */
export const login = (data) => request.post('/auth/login', data)

/**
 * 退出登录：后端会把该 token 的 jti 写入 Redis 黑名单。
 * ⚠️ 必须在本地清 token *之前* 调用，否则拦截器拿不到 Authorization 头。
 */
export const logout = () => request.post('/auth/logout')

/**
 * 运营端登录 —— 对应 OpsAuthController（/api/admin/auth）。
 * @param {{username: string, password: string}} data
 * @returns {Promise<object>} LoginVO，其中 role 为 1~4（运营角色码）
 */
export const adminLogin = (data) => request.post('/admin/auth/login', data)