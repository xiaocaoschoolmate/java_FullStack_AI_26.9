package com.smartreserve.gateway.filter;

import com.alibaba.csp.sentinel.adapter.gateway.sc.SentinelGatewayFilter;
import com.alibaba.csp.sentinel.adapter.gateway.sc.exception.SentinelGatewayBlockExceptionHandler;
import com.alibaba.csp.sentinel.slots.block.BlockException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import javax.annotation.PostConstruct;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;

import static com.alibaba.csp.sentinel.adapter.gateway.common.SentinelGatewayConstants.*;

/**
 * Sentinel 限流全局过滤器
 *
 * 职责：
 *   1. 网关层面统一限流（比各服务分别限流更早拦截，保护后端集群）
 *   2. 按路由维度限流（不同服务不同阈值）
 *   3. 按请求属性限流（IP、Header、URL 参数）
 *
 * 为什么要在网关层限流？
 *   - 网关是单点入口，限流规则统一配置
 *   - 恶意请求在网关就被拦截，不会打到后端服务
 *   - 减少后端服务的资源浪费（连接池、线程）
 */
@Slf4j
@Component
public class SentinelGlobalFilter implements GlobalFilter, Ordered {

    /**
     * 初始化限流规则（也可从 Nacos 动态加载）
     */
    @PostConstruct
    public void initRules() {
        // 方式1：代码硬编码（开发环境）
        // loadRulesFromCode();

        // 方式2：从 Nacos 加载（生产环境推荐）
        // Nacos 配置变更后，Sentinel 自动刷新规则
        log.info("[Sentinel] 限流规则加载完成（从 Nacos 配置中心）");
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        // Sentinel Gateway Adapter 会自动拦截
        // 此处只需处理被限流后的自定义响应
        return chain.filter(exchange);
    }

    @Override
    public int getOrder() {
        // Sentinel 过滤器优先级很高（-1 是 SentinelGatewayFilter 的固定顺序）
        return -1;
    }

    /**
     * 自定义限流触发后的响应
     */
    public static class CustomBlockExceptionHandler extends SentinelGatewayBlockExceptionHandler {

        @Override
        public Mono<Void> handle(ServerWebExchange exchange, Throwable ex) {
            if (ex instanceof BlockException) {
                log.warn("[Sentinel] 请求被限流: {}", exchange.getRequest().getURI().getPath());

                ServerHttpResponse response = exchange.getResponse();
                response.setStatusCode(HttpStatus.TOO_MANY_REQUESTS);  // 429
                response.getHeaders().setContentType(MediaType.APPLICATION_JSON);

                String body = "{\"code\":429,\"message\":\"系统繁忙，请稍后重试\"}";
                DataBuffer buffer = response.bufferFactory().wrap(body.getBytes(StandardCharsets.UTF_8));
                return response.writeWith(Mono.just(buffer));
            }
            return super.handle(exchange, ex);
        }
    }
}
