package com.smartreserve.common.util;

import cn.hutool.core.date.DateUtil;
import cn.hutool.jwt.JWT;
import cn.hutool.jwt.JWTValidator;
import com.smartreserve.common.exception.BizException;
import com.smartreserve.common.result.ResultCode;
import com.smartreserve.config.properties.JwtProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * JWT 工具类
 *
 * <p><b>职责</b>：签发与校验 JWT（JSON Web Token），是「无状态鉴权」的核心。</p>
 *
 * <p><b>一、JWT 的结构与原理（面试必问）</b></p>
 * <pre>
 *   Header . Payload . Signature
 *   ──────   ───────   ─────────
 *   eyJhbGc   eyJ1c2Vy   SflKxwRJSM
 *
 *   Header    ：{"alg":"HS256","typ":"JWT"}  —— 声明签名算法
 *   Payload   ：{"userId":10001,"role":1,"exp":1789560000,"jti":"uuid"}
 *               ⚠️ 只是 Base64 编码，【不是加密】！任何人都能解开看内容
 *   Signature ：HMACSHA256(base64(header) + "." + base64(payload), secret)
 *               —— 只有持有 secret 的服务端能生成，用于验证「内容未被篡改」
 * </pre>
 *
 * <p><b>二、⚠️ 使用 JWT 的三条铁律</b></p>
 * <ol>
 *   <li><b>绝不在 Payload 里放敏感信息</b>：手机号、密码、身份证都不能放
 *       —— 它是 Base64 编码而非加密，前端随手就能解开。</li>
 *   <li><b>Secret 必须足够长且保密</b>：HS256 要求密钥 ≥ 256 bit（32 字节）。
 *       密钥泄露 = 任何人都能伪造任意用户的 token。</li>
 *   <li><b>必须校验 exp（过期时间）</b>：
 *       只验签名不验过期，等于签发了「永久有效」的通行证。
 *       ⚠️ 这是 JWT 使用中最常见的安全漏洞。</li>
 * </ol>
 *
 * <p><b>三、为什么本项目用 hutool JWT 而不是 jjwt</b></p>
 * <table border="1">
 *   <tr><th>维度</th><th>hutool JWT（本项目）</th><th>jjwt</th></tr>
 *   <tr><td>依赖</td><td>✅ <b>hutool-all 已包含，零新增依赖</b></td>
 *       <td>需新增 3 个 artifact（jjwt-api / jjwt-impl / jjwt-jackson）</td></tr>
 *   <tr><td>API</td><td>链式，简洁</td><td>Builder 模式，更规范但更啰嗦</td></tr>
 *   <tr><td>能力</td><td>HS256/384/512、RS、ES 齐全</td><td>功能更全（含 JWK Set 等）</td></tr>
 * </table>
 * <p>结论：学习项目的鉴权需求（HS256 + 过期校验）hutool 完全够用，
 * 且避免引入新依赖。若将来需要对接第三方 IdP（JWK Set、OIDC），再换成 jjwt/nimbus。</p>
 *
 * <p><b>四、⚠️ JWT 的固有缺陷：无法主动失效</b></p>
 * <ul>
 *   <li>无状态是 JWT 的优点（服务端不存 session，天然支持水平扩展），
 *       但也是缺点：<b>签发后无法撤回</b>。
 *       用户改密码、账号被封禁，旧 token 在过期前仍然有效。</li>
 *   <li><b>标准解法一（黑名单）</b>：把需要作废的 token 的 {@code jti} 写入 Redis，
 *       校验时先查黑名单。代价是重新引入了「有状态」，但只存被作废的那一小部分。</li>
 *   <li><b>标准解法二（短有效期 + 刷新令牌）</b>：
 *       access token 只给 15 分钟，另发一个长有效期的 refresh token 换新。
 *       即使 access token 泄露，危害窗口也只有 15 分钟。</li>
 *   <li>本项目采用<b>方案一</b>（黑名单），因为实现简单且能覆盖「封禁账号」这个高频需求。
 *       生产环境建议两者结合。</li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li>{@code jti}（JWT ID）：token 的唯一标识，是实现黑名单的前提。</li>
 *   <li>{@code iat}（Issued At）：签发时间，用于排查「这个 token 是什么时候发的」。</li>
 *   <li>{@code JWTValidator.validateDate()}：hutool 提供的过期校验，
 *       会同时检查 {@code exp}（过期）与 {@code nbf}（生效时间）。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class JwtUtil {

    private final JwtProperties jwtProperties;

    /**
     * 载荷字段：用户 ID
     */
    public static final String CLAIM_USER_ID = "userId";

    /**
     * 载荷字段：角色（C端为 null，运营端为 1~4）
     */
    public static final String CLAIM_ROLE = "role";

    /**
     * 载荷字段：账号类型（1 C端用户 / 2 运营账号）
     * <p>⚠️ 必须区分：否则 C 端用户 token 可以直接调用运营端接口（越权）。</p>
     */
    public static final String CLAIM_USER_TYPE = "userType";

    /**
     * 载荷字段：JWT ID（用于黑名单）
     */
    public static final String CLAIM_JTI = "jti";

    /**
     * 账号类型：C端用户
     */
    public static final int USER_TYPE_CLIENT = 1;

    /**
     * 账号类型：运营账号
     */
    public static final int USER_TYPE_OPS = 2;

    // ==================================================================================
    //  一、签发 Token
    // ==================================================================================

    /**
     * 为 C 端用户签发 token。
     *
     * @param userId 用户 ID
     * @return JWT 字符串
     */
    public String createClientToken(Long userId) {
        return createToken(userId, null, USER_TYPE_CLIENT);
    }

    /**
     * 为运营账号签发 token。
     *
     * @param opsUserId 运营账号 ID
     * @param role      角色码
     * @return JWT 字符串
     */
    public String createOpsToken(Long opsUserId, Integer role) {
        return createToken(opsUserId, role, USER_TYPE_OPS);
    }

    /**
     * 签发 token（内部统一实现）。
     *
     * @param subjectId 主体 ID（用户 ID 或运营账号 ID）
     * @param role      角色（可为 null）
     * @param userType  账号类型
     * @return JWT 字符串
     */
    private String createToken(Long subjectId, Integer role, int userType) {
        // 校验密钥是否已配置且长度足够
        ensureSecretConfigured();

        long now = System.currentTimeMillis();
        Date issuedAt = new Date(now);
        Date expiresAt = new Date(now + jwtProperties.getExpireMinutes() * 60 * 1000);

        Map<String, Object> payload = new HashMap<>(8);
        payload.put(CLAIM_USER_ID, subjectId);
        payload.put(CLAIM_USER_TYPE, userType);
        // jti：token 唯一标识，是实现「主动作废（黑名单）」的前提
        payload.put(CLAIM_JTI, UUID.randomUUID().toString().replace("-", ""));
        if (role != null) {
            payload.put(CLAIM_ROLE, role);
        }

        String token = JWT.create()
                .addPayloads(payload)
                .setIssuedAt(issuedAt)
                .setExpiresAt(expiresAt)
                .setKey(secretBytes())
                .sign();

        log.debug("[JWT签发] subjectId={}, userType={}, expiresAt={}",
                subjectId, userType, DateUtil.formatDateTime(expiresAt));
        return token;
    }

    // ==================================================================================
    //  二、校验与解析 Token
    // ==================================================================================

    /**
     * 校验 token 并返回载荷。
     *
     * <p><b>⚠️ 校验必须包含两步，缺一不可</b>：</p>
     * <ol>
     *   <li><b>验签</b>（{@code jwt.verify()}）：确认内容未被篡改、且由本服务签发。</li>
     *   <li><b>验期</b>（{@code JWTValidator.validateDate()}）：确认 token 未过期。
     *       只验签不验期是最常见的安全漏洞。</li>
     * </ol>
     *
     * @param token JWT 字符串
     * @return 解析后的载荷对象
     * @throws BizException token 非法或已过期时抛出
     */
    public JWTPayload parseAndValidate(String token) {
        if (!StringUtils.hasText(token)) {
            throw new BizException(ResultCode.UNAUTHORIZED);
        }
        ensureSecretConfigured();

        try {
            JWT jwt = JWT.of(token).setKey(secretBytes());

            // 第一步：验签 —— 防篡改
            if (!jwt.verify()) {
                log.warn("[JWT校验] 签名验证失败，token 可能被篡改");
                throw new BizException(ResultCode.TOKEN_INVALID);
            }

            // 第二步：验期 —— 防过期
            // ⚠️ JWTValidator 会同时校验 exp（过期时间）与 nbf（生效时间）
            JWTValidator.of(jwt).validateDate(DateUtil.date());

            return extractPayload(jwt);

        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            // hutool 在 token 格式错误 / 过期时抛 JWTException 或 ValidateException
            log.warn("[JWT校验] token 校验失败: {}", e.getMessage());
            throw new BizException(ResultCode.TOKEN_EXPIRED, "登录已过期，请重新登录");
        }
    }

    /**
     * 从 JWT 对象中提取载荷。
     *
     * @param jwt 已验签的 JWT 对象
     * @return 载荷对象
     */
    private JWTPayload extractPayload(JWT jwt) {
        Long subjectId = Long.valueOf(jwt.getPayload(CLAIM_USER_ID).toString());
        Object roleObj = jwt.getPayload(CLAIM_ROLE);
        Object typeObj = jwt.getPayload(CLAIM_USER_TYPE);
        Object jtiObj = jwt.getPayload(CLAIM_JTI);

        return new JWTPayload(
                subjectId,
                roleObj == null ? null : Integer.valueOf(roleObj.toString()),
                typeObj == null ? USER_TYPE_CLIENT : Integer.valueOf(typeObj.toString()),
                jtiObj == null ? null : jtiObj.toString()
        );
    }

    /**
     * 获取 token 的过期时间（用于计算 Redis 黑名单的 TTL）。
     *
     * <p><b>为什么需要它</b>：把 token 加入黑名单时，
     * Redis key 的 TTL 应该设为「token 剩余有效期」而非固定值 ——
     * token 自然过期后，黑名单记录也就没有存在的必要了。</p>
     *
     * @param token JWT 字符串
     * @return 过期时间戳（毫秒），解析失败时返回当前时间
     */
    public long getExpireAtMillis(String token) {
        try {
            JWT jwt = JWT.of(token);
            Object exp = jwt.getPayload(JWT.EXPIRES_AT);
            if (exp == null) {
                return System.currentTimeMillis();
            }
            // hutool 的 exp 是「秒级」时间戳，需转成毫秒
            return Long.parseLong(exp.toString()) * 1000L;
        } catch (Exception e) {
            return System.currentTimeMillis();
        }
    }

    /**
     * 获取 token 的 jti（用于黑名单）。
     *
     * <p><b>⚠️ 本方法必须验签（安全边界，2026-10-07 修复）</b></p>
     * <p>唯一调用方是 {@code AuthService.logout()}，而 {@code /api/auth/logout} 在 JWT
     * <b>白名单</b>里（无需任何凭证即可调用）。若不验签，攻击者可用
     * 「任意 payload + 乱填签名」的伪造 token 调用登出，导致：</p>
     * <ol>
     *   <li>往 Redis 写入<b>任意 key</b>（jti 完全由攻击者控制）；</li>
     *   <li>TTL 由 payload 里的 {@code exp} 决定，可长达数十年。</li>
     * </ol>
     * <p>叠加 {@code maxmemory-policy=noeviction}，这是一个<b>内存填充 DoS</b>：
     * 内存写满后全站写入失败（库存预扣、限购、幂等全部不可用）。</p>
     *
     * <p><b>⚠️ 为什么用 {@code verify()} 而不是 {@code validateDate()}</b>：
     * {@code verify()} 只验签名、<b>不验期</b> —— 这正是登出需要的语义：
     * 已过期的 token 也必须能被登出（幂等），否则用户会遇到「登不出去」。
     * 所以这里「只验签、不验期」是刻意的，不是遗漏。</p>
     *
     * @param token JWT 字符串
     * @return jti；<b>签名非法</b>、格式错误或缺 jti 时返回 null
     */
    public String getJti(String token) {
        try {
            JWT jwt = JWT.of(token).setKey(secretBytes());
            if (!jwt.verify()) {
                log.warn("[JWT] token 签名非法，拒绝提取 jti（防止伪造 token 写黑名单）");
                return null;
            }
            Object jti = jwt.getPayload(CLAIM_JTI);
            return jti == null ? null : jti.toString();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 计算 token 剩余有效秒数（用于设置 Redis TTL）。
     *
     * @param token JWT 字符串
     * @return 剩余秒数，已过期时返回 0
     */
    public long getRemainingSeconds(String token) {
        long remaining = (getExpireAtMillis(token) - System.currentTimeMillis()) / 1000;
        return Math.max(remaining, 0);
    }

    // ==================================================================================
    //  私有辅助方法
    // ==================================================================================

    /**
     * 获取密钥字节数组。
     *
     * @return 密钥字节
     */
    private byte[] secretBytes() {
        return jwtProperties.getSecret().getBytes(StandardCharsets.UTF_8);
    }

    /**
     * 校验密钥是否已配置且长度足够
     *
     * <p><b>为什么要校验长度</b>：HS256 算法要求密钥长度 ≥ 256 bit（32 字节）。
     * 密钥过短会显著降低签名强度，理论上可被暴力破解。
     * 在<b>签发时</b>就校验（而非校验时），能让问题在开发期暴露，
     * 而不是等到上线后被安全扫描发现。</p>
     *
     * @throws BizException 密钥未配置或过短时抛出
     */
    private void ensureSecretConfigured() {
        String secret = jwtProperties.getSecret();
        if (!StringUtils.hasText(secret)) {
            throw new BizException(ResultCode.INTERNAL_SERVER_ERROR, "JWT 密钥未配置");
        }
        if (secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new BizException(ResultCode.INTERNAL_SERVER_ERROR,
                    "JWT 密钥长度不足 32 字节，HS256 算法要求至少 256 bit");
        }
    }

    /**
     * JWT 载荷数据载体。
     *
     * <p>用 record 而非 Map：<b>类型安全 + 字段固定</b>。
     * 用 Map 的话，每个使用方都要写 {@code payload.get("userId")} 然后强转，
     * 字段名写错只有运行时才发现。</p>
     *
     * @param subjectId 主体 ID
     * @param role      角色（C 端为 null）
     * @param userType  账号类型（1 C端 / 2 运营端）
     * @param jti       token 唯一标识
     */
    public record JWTPayload(Long subjectId, Integer role, int userType, String jti) {

        /**
         * 是否为 C 端用户 token。
         *
         * @return true 表示 C 端
         */
        public boolean isClient() {
            return userType == USER_TYPE_CLIENT;
        }

        /**
         * 是否为运营端 token。
         *
         * @return true 表示运营端
         */
        public boolean isOps() {
            return userType == USER_TYPE_OPS;
        }
    }
}
