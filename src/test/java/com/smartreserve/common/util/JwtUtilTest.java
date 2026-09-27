package com.smartreserve.common.util;

import com.smartreserve.common.exception.BizException;
import com.smartreserve.common.result.ResultCode;
import com.smartreserve.config.properties.JwtProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link JwtUtil} 单元测试。
 *
 * <p><b>为什么要测</b>：JWT 是「鉴权」的唯一入口，且它同时承担两道安全职责 ——
 * <b>验签</b>（防篡改）与 <b>验期</b>（防过期）。只验签不验期是最常见的安全漏洞，
 * 而这两条路径都无法靠人工点页面发现，必须由测试锁住。</p>
 *
 * <p><b>本测试覆盖</b>：签发/解析往返、C 端与运营端身份隔离、篡改拒绝、换密钥拒绝、
 * 过期拒绝、空 token 拒绝、密钥缺失/过短时 fail-fast。</p>
 *
 * <p>⚠️ 纯单元测试，不依赖 Spring 容器与 Redis（黑名单校验在拦截器层，不属本类职责）。</p>
 *
 * @author smart-reserve
 */
@DisplayName("JwtUtil 签发与校验")
class JwtUtilTest {

    /** 合法密钥：长度 &gt;= 32 字节（HS256 要求 256 bit） */
    private static final String VALID_SECRET = "smart-reserve-test-secret-key-at-least-32-bytes";

    private JwtProperties properties;
    private JwtUtil jwtUtil;

    @BeforeEach
    void setUp() {
        properties = newProperties(VALID_SECRET, 120L);
        jwtUtil = new JwtUtil(properties);
    }

    private JwtProperties newProperties(String secret, long expireMinutes) {
        JwtProperties p = new JwtProperties();
        p.setSecret(secret);
        p.setExpireMinutes(expireMinutes);
        return p;
    }

    @Nested
    @DisplayName("一、签发与解析往返")
    class RoundTrip {

        @Test
        @DisplayName("C 端 token：subjectId / userType / jti 正确，role 为空")
        void clientTokenRoundTrip() {
            String token = jwtUtil.createClientToken(12345L);
            assertThat(token).isNotBlank();

            JwtUtil.JWTPayload payload = jwtUtil.parseAndValidate(token);
            assertThat(payload.subjectId()).isEqualTo(12345L);
            assertThat(payload.userType()).isEqualTo(JwtUtil.USER_TYPE_CLIENT);
            assertThat(payload.role()).isNull();
            assertThat(payload.jti()).isNotBlank();
            assertThat(payload.isClient()).isTrue();
            assertThat(payload.isOps()).isFalse();
        }

        @Test
        @DisplayName("运营端 token：userType=2 且保留 role（用于权限分级）")
        void opsTokenRoundTrip() {
            String token = jwtUtil.createOpsToken(88L, 3);

            JwtUtil.JWTPayload payload = jwtUtil.parseAndValidate(token);
            assertThat(payload.subjectId()).isEqualTo(88L);
            assertThat(payload.userType()).isEqualTo(JwtUtil.USER_TYPE_OPS);
            assertThat(payload.role()).isEqualTo(3);
            assertThat(payload.isOps()).isTrue();
            assertThat(payload.isClient()).isFalse();
        }

        @Test
        @DisplayName("每次签发的 jti 都不同（黑名单机制的前提）")
        void jtiIsUniquePerToken() {
            String t1 = jwtUtil.createClientToken(1L);
            String t2 = jwtUtil.createClientToken(1L);

            assertThat(jwtUtil.getJti(t1)).isNotEqualTo(jwtUtil.getJti(t2));
            assertThat(jwtUtil.getJti(t1)).isEqualTo(jwtUtil.parseAndValidate(t1).jti());
        }

        @Test
        @DisplayName("剩余有效期与过期时间戳可用（供 Redis 黑名单 TTL 使用）")
        void expiryHelpersWork() {
            String token = jwtUtil.createClientToken(1L);

            long remaining = jwtUtil.getRemainingSeconds(token);
            // 120 分钟有效期，允许一点执行耗时
            assertThat(remaining).isBetween(7100L, 7200L);
            assertThat(jwtUtil.getExpireAtMillis(token)).isGreaterThan(System.currentTimeMillis());
        }
    }

    @Nested
    @DisplayName("二、安全拒绝路径")
    class Rejection {

        @Test
        @DisplayName("空 / 空白 token 一律 UNAUTHORIZED")
        void blankTokenIsRejected() {
            for (String blank : new String[]{null, "", "   "}) {
                assertThatThrownBy(() -> jwtUtil.parseAndValidate(blank))
                        .as("token=[%s]", blank)
                        .isInstanceOf(BizException.class)
                        .satisfies(e -> assertThat(((BizException) e).getCode())
                                .isEqualTo(ResultCode.UNAUTHORIZED.getCode()));
            }
        }

        @Test
        @DisplayName("载荷被篡改的 token 必须被拒绝（验签生效）")
        void tamperedPayloadIsRejected() {
            String token = jwtUtil.createClientToken(1L);
            String[] parts = token.split("\\.");
            assertThat(parts).hasSize(3);

            // 只改载荷段的一个字符：签名不再匹配，但格式仍是合法 base64url
            char original = parts[1].charAt(10);
            char replacement = original == 'A' ? 'B' : 'A';
            String tampered = parts[0]
                    + "." + parts[1].substring(0, 10) + replacement + parts[1].substring(11)
                    + "." + parts[2];

            assertThat(tampered).isNotEqualTo(token);
            assertRejected(tampered);
        }

        @Test
        @DisplayName("用其它密钥签发的 token 必须被拒绝（防伪造）")
        void tokenSignedByAnotherSecretIsRejected() {
            JwtUtil attacker = new JwtUtil(newProperties(
                    "another-secret-key-which-is-long-enough-32b", 120L));
            String forgedToken = attacker.createClientToken(999L);

            assertThatThrownBy(() -> jwtUtil.parseAndValidate(forgedToken)).isInstanceOf(BizException.class);
            assertRejected(forgedToken);
        }

        @Test
        @DisplayName("已过期的 token 必须被拒绝（验期生效）")
        void expiredTokenIsRejected() {
            // 有效期 -1 分钟 → 过期时间落在过去
            JwtUtil expiredIssuer = new JwtUtil(newProperties(VALID_SECRET, -1L));
            String expiredToken = expiredIssuer.createClientToken(1L);

            assertThatThrownBy(() -> jwtUtil.parseAndValidate(expiredToken))
                    .isInstanceOf(BizException.class)
                    .satisfies(e -> assertThat(((BizException) e).getCode())
                            .isEqualTo(ResultCode.TOKEN_EXPIRED.getCode()));
        }

        /**
         * 断言「被拒绝」而非绑定具体错误码：
         * 验签失败走 {@code TOKEN_INVALID}，解析期抛错走 {@code TOKEN_EXPIRED}，
         * 两者都属正确拒绝，不应把测试耦合到 hutool 的内部分支。
         */
        private void assertRejected(String token) {
            assertThatThrownBy(() -> jwtUtil.parseAndValidate(token))
                    .isInstanceOf(BizException.class)
                    .satisfies(e -> assertThat(((BizException) e).getCode())
                            .isIn(ResultCode.TOKEN_INVALID.getCode(), ResultCode.TOKEN_EXPIRED.getCode()));
        }
    }

    @Nested
    @DisplayName("三、密钥配置 fail-fast")
    class SecretGuard {

        @Test
        @DisplayName("密钥未配置时签发立即失败（不静默用弱默认值）")
        void missingSecretFailsFast() {
            JwtUtil noSecret = new JwtUtil(newProperties(null, 120L));

            assertThatThrownBy(() -> noSecret.createClientToken(1L))
                    .isInstanceOf(BizException.class)
                    .hasMessageContaining("密钥未配置");
        }

        @Test
        @DisplayName("密钥短于 32 字节时签发立即失败（HS256 要求 256 bit）")
        void shortSecretFailsFast() {
            JwtUtil weak = new JwtUtil(newProperties("too-short-secret", 120L));

            assertThatThrownBy(() -> weak.createClientToken(1L))
                    .isInstanceOf(BizException.class)
                    .hasMessageContaining("32");
        }
    }
}