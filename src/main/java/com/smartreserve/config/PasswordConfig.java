package com.smartreserve.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * 密码加密配置
 *
 * <p><b>职责</b>：提供 {@link PasswordEncoder} Bean，用于运营账号密码的加密与校验。</p>
 *
 * <p><b>一、为什么必须用 BCrypt 而不是 MD5/SHA1</b></p>
 * <table border="1">
 *   <tr><th>特性</th><th>MD5 / SHA1</th><th>BCrypt（本项目）</th></tr>
 *   <tr><td>设计目的</td><td>校验数据完整性</td><td>存储密码</td></tr>
 *   <tr><td>计算速度</td><td>极快（微秒级）</td>
 *       <td>慢（约 100ms）—— <b>这是刻意的</b>，让暴力破解不可行</td></tr>
 *   <tr><td>盐值</td><td>❌ 无（相同密码哈希相同，彩虹表一击即破）</td>
 *       <td>✅ 自带随机盐（相同密码每次哈希都不同）</td></tr>
 *   <tr><td>抗 GPU 破解</td><td>❌ GPU 每秒可算数十亿次</td>
 *       <td>✅ 计算强度可调（strength），可随硬件发展提升</td></tr>
 *   <tr><td>加盐方式</td><td>需手动实现，极易写错（盐值复用、盐值可预测）</td>
 *       <td>✅ 哈希串自带盐值（格式：{@code $2a$10$saltAndHash}），无需额外字段</td></tr>
 * </table>
 *
 * <p><b>二、strength 参数怎么选</b></p>
 * <ul>
 *   <li>strength 是 2 的指数，默认 10 表示 {@code 2^10 = 1024} 轮哈希。</li>
 *   <li>选值标准：<b>让单次校验耗时约 100ms</b>。
 *       这个时间对正常登录完全无感，但让攻击者的暴力破解速度下降 5~6 个数量级。</li>
 *   <li>strength 每 +1，耗时翻倍。建议 10~12，并随服务器性能提升而调整。</li>
 * </ul>
 *
 * <p><b>三、⚠️ 密码校验的正确姿势</b></p>
 * <pre>{@code
 * // ❌ 错误：先加密再比较字符串
 * boolean ok = encoder.encode(rawPassword).equals(storedHash);
 * // 每次 encode 都会生成新的随机盐，结果必然不同 → 永远返回 false
 *
 * // ✅ 正确：用 matches 方法（内部会从 storedHash 中提取盐值）
 * boolean ok = encoder.matches(rawPassword, storedHash);
 * }</pre>
 * <p>这是 BCrypt 使用中最常见的错误，务必注意。</p>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li>本项目只引入 {@code spring-security-crypto}（约 120KB，无强制传递依赖），
 *       <b>不引入完整的 {@code spring-boot-starter-security}</b>。
 *       理由：完整 starter 会自动启用一系列默认安全策略（如全局 CSRF、Basic Auth、
 *       默认登录页），需要额外配置才能关闭，对「只需要密码加密 + 自定义 JWT 鉴权」的场景是负担。</li>
 *   <li><b>为什么把 PasswordEncoder 定义为 Bean 而不是到处 new</b>：
 *       ① 统一强度参数，避免不同地方用不同 strength；
 *       ② 未来若切换到 Argon2 / PBKDF2，只需改这一个 Bean，业务代码零改动。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Configuration
public class PasswordConfig {

    /**
     * BCrypt 计算强度。
     * <p>10 表示 2^10 = 1024 轮，单次校验约 100ms，是「安全性与体验」的平衡点。</p>
     */
    private static final int BCRYPT_STRENGTH = 10;

    /**
     * 密码编码器。
     *
     * @return BCrypt 密码编码器
     */
    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder(BCRYPT_STRENGTH);
    }
}
