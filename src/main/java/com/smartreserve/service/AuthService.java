package com.smartreserve.service;

import com.smartreserve.dto.auth.LoginDTO;
import com.smartreserve.dto.auth.OpsLoginDTO;
import com.smartreserve.vo.auth.LoginVO;

/**
 * 鉴权服务接口
 *
 * <p><b>职责</b>：手机验证码发送、C 端登录（含自动注册）、运营端登录、登出。</p>
 *
 * <p><b>一、C 端登录的完整流程</b></p>
 * <pre>
 *   ① 前端调 /api/auth/code 发送验证码
 *        → 校验手机号格式
 *        → 检查发送频率（Redis：60 秒内只能发一次）
 *        → 生成 6 位随机码，写 Redis（TTL 5 分钟）
 *        → 调用短信服务（学习项目：打印到控制台）
 *
 *   ② 前端调 /api/auth/login 提交手机号 + 验证码
 *        → 校验验证码（比对 Redis，成功后【立即删除】防重放）
 *        → 查用户表：存在则登录，不存在则【自动注册】
 *        → 校验账号状态（冻结/注销则拒绝）
 *        → 签发 JWT，返回 token + 脱敏用户信息
 * </pre>
 *
 * <p><b>二、⚠️ 三个必须做对的安全细节</b></p>
 * <table border="1">
 *   <tr><th>#</th><th>细节</th><th>做错的后果</th></tr>
 *   <tr><td>1</td><td>验证码校验成功后<b>立即删除</b></td>
 *       <td>同一个验证码可被重复使用（重放攻击）。
 *           攻击者截获一次验证码后，可在 5 分钟内无限次登录</td></tr>
 *   <tr><td>2</td><td>验证码比对使用<b>常量时间比较</b></td>
 *       <td>普通字符串比较会「短路返回」，攻击者可通过响应时间差异
 *           逐位猜测验证码（时序攻击）。⚠️ 学习项目可忽略，但要知情</td></tr>
 *   <tr><td>3</td><td>账号状态校验在<b>签发 token 之前</b></td>
 *       <td>已冻结用户仍能拿到 token，虽然拦截器会再校验一次，
 *           但多一道防线总比少一道好</td></tr>
 * </table>
 *
 * <p><b>三、⚠️ 运营端登录为什么需要「失败锁定」</b></p>
 * <ul>
 *   <li>运营账号的用户名是<b>可枚举</b>的（admin、operator、姓名拼音...），
 *       不像 C 端手机号那样需要先知道号码。</li>
 *   <li>这意味着攻击者可以直接对 {@code admin} 账号做密码爆破。</li>
 *   <li>因此必须有「连续失败 N 次锁定 M 分钟」的保护，
 *       把爆破的成功率压到可忽略。</li>
 *   <li>⚠️ 锁定计数<b>按用户名</b>而非按 IP：
 *       按 IP 会被「分布式 IP 爆破」绕过；按用户名则直接保护了目标账号本身。</li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>登录接口必须限流</b>：它是最容易被暴力破解的入口。
 *       本项目通过「验证码发送频率限制 + 运营端失败锁定」两层防护。</li>
 *   <li><b>登出在 JWT 下如何实现</b>：JWT 无状态，服务端「忘不掉」已签发的 token。
 *       所以登出 = 把该 token 的 {@code jti} 写入 Redis 黑名单，
 *       TTL 设为 token 的剩余有效期。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
public interface AuthService {

    /**
     * 发送手机验证码。
     *
     * @param mobile 手机号
     * @param clientIp 客户端 IP（用于 IP 维度限流，可传 null）
     */
    void sendVerifyCode(String mobile, String clientIp);

    /**
     * C 端用户登录（手机号 + 验证码，不存在则自动注册）。
     *
     * @param dto 登录参数
     * @return 登录结果（含 token）
     */
    LoginVO loginByMobile(LoginDTO dto);

    /**
     * 运营账号登录（用户名 + 密码）。
     *
     * @param dto 登录参数
     * @return 登录结果（含 token）
     */
    LoginVO opsLogin(OpsLoginDTO dto);

    /**
     * 登出（把 token 加入黑名单）。
     *
     * @param token 当前请求携带的 token
     */
    void logout(String token);
}
