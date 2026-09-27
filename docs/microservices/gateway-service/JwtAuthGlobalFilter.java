package com.smartreserve.gateway.filter;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.util.AntPathMatcher;
import org.springframework.util.CollectionUtils;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * JWT 鉴权全局过滤器
 *
 * 职责：
 *   1. 白名单路径直接放行（登录、注册、Swagger、健康检查）
 *   2. 非白名单请求必须携带有效 JWT Token
 *   3. 解析 Token 中的用户信息，写入请求头传递给下游服务
 *
 * 为什么用 GlobalFilter 而不是 GatewayFilter？
 *   - GlobalFilter 对所有路由生效，无需在每个路由上单独配置
 *   - GatewayFilter 是针对特定路由的局部过滤器
 */
@Slf4j
@Component
public class JwtAuthGlobalFilter implements GlobalFilter, Ordered {

    /**
     * JWT 签名密钥（生产环境应从 Nacos 配置中心读取，支持热更新）
     */
    private static final String SECRET_KEY = "SmartReserveSuperSecretKeyForJWTSigning2024!!!";

    /**
     * 白名单路径（无需鉴权）
     */
    private static final List<String> WHITE_LIST = List.of(
            "/api/auth/**",           // 登录、注册
            "/api/admin/auth/**",      // 运维登录
            "/swagger-ui/**",          // Swagger 文档
            "/v3/api-docs/**",         // OpenAPI 规范
            "/actuator/health",        // 健康检查
            "/error"                   // 错误页面
    );

    private final AntPathMatcher pathMatcher = new AntPathMatcher();

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        ServerHttpRequest request = exchange.getRequest();
        String path = request.getURI().getPath();

        // ========== 1. 白名单放行 ==========
        if (isWhiteList(path)) {
            log.debug("[Gateway] 白名单放行: {}", path);
            return chain.filter(exchange);
        }

        // ========== 2. 提取 Token ==========
        String token = extractToken(request);
        if (!StringUtils.hasText(token)) {
            log.warn("[Gateway] 请求未携带 Token: {}", path);
            return unauthorized(exchange.getResponse(), "请先登录");
        }

        // ========== 3. 验证 Token ==========
        Claims claims;
        try {
            SecretKey key = Keys.hmacShaKeyFor(SECRET_KEY.getBytes(StandardCharsets.UTF_8));
            claims = Jwts.parserBuilder()
                    .setSigningKey(key)
                    .build()
                    .parseClaimsJws(token)
                    .getBody();
        } catch (Exception e) {
            log.warn("[Gateway] Token 验证失败: {}, 错误: {}", path, e.getMessage());
            return unauthorized(exchange.getResponse(), "登录已过期，请重新登录");
        }

        // ========== 4. 用户信息写入请求头（透传给下游服务）==========
        String userId = claims.getSubject();
        String username = claims.get("username", String.class);
        String role = claims.get("role", String.class);

        ServerHttpRequest mutatedRequest = request.mutate()
                .header("X-User-Id", userId)
                .header("X-User-Name", username)
                .header("X-User-Role", role)
                .build();

        log.debug("[Gateway] 鉴权通过: userId={}, path={}", userId, path);

        // 继续转发到下游服务
        return chain.filter(exchange.mutate().request(mutatedRequest).build());
    }

    /**
     * 过滤器优先级（数字越小越先执行）
     * 鉴权过滤器必须在日志、限流之前执行
     */
    @Override
    public int getOrder() {
        return -100;
    }

    /**
     * 判断路径是否在白名单中
     */
    private boolean isWhiteList(String path) {
        return WHITE_LIST.stream().anyMatch(pattern -> pathMatcher.match(pattern, path));
    }

    /**
     * 从请求头中提取 Bearer Token
     */
    private String extractToken(ServerHttpRequest request) {
        List<String> headers = request.getHeaders().getOrEmpty("Authorization");
        if (CollectionUtils.isEmpty(headers)) {
            return null;
        }
        String bearer = headers.get(0);
        if (StringUtils.hasText(bearer) && bearer.startsWith("Bearer ")) {
            return bearer.substring(7);
        }
        return null;
    }

    /**
     * 返回 401 未授权响应
     */
    private Mono<Void> unauthorized(ServerHttpResponse response, String message) {
        response.setStatusCode(HttpStatus.UNAUTHORIZED);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        String body = String.format("{\"code\":401,\"message\":\"%s\"}", message);
        DataBuffer buffer = response.bufferFactory().wrap(body.getBytes(StandardCharsets.UTF_8));
        return response.writeWith(Mono.just(buffer));
    }
}
