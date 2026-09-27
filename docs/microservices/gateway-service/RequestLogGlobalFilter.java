package com.smartreserve.gateway.filter;

import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.UUID;

/**
 * 请求日志全局过滤器
 *
 * 职责：
 *   1. 为每个请求生成唯一 TraceID（全链路追踪）
 *   2. 记录请求进入和离开的耗时
 *   3. 记录请求路径、方法、状态码
 *
 * 为什么放在网关层记录？
 *   - 网关是统一入口，一个请求只记录一次，避免各服务重复记录
 *   - 包含完整信息（请求 + 响应），单服务只能记录一半
 *   - 不侵入业务代码，业务服务无感知
 */
@Slf4j
@Component
public class RequestLogGlobalFilter implements GlobalFilter, Ordered {

    /**
     * TraceID 请求头名（全链路传递）
     */
    private static final String TRACE_ID_HEADER = "X-Trace-Id";

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        ServerHttpRequest request = exchange.getRequest();
        long startTime = System.currentTimeMillis();

        // ========== 1. 生成或复用 TraceID ==========
        String traceId = request.getHeaders().getFirst(TRACE_ID_HEADER);
        if (traceId == null) {
            traceId = UUID.randomUUID().toString().replace("-", "");
        }

        // 写入请求头，透传给下游服务
        String finalTraceId = traceId;
        ServerHttpRequest mutatedRequest = request.mutate()
                .header(TRACE_ID_HEADER, finalTraceId)
                .build();

        String path = request.getURI().getPath();
        String method = request.getMethodValue();
        String clientIp = getClientIp(request);

        // ========== 2. 记录请求进入 ==========
        log.info("[Gateway] [请求进入] traceId={}, method={}, path={}, clientIp={}",
                finalTraceId, method, path, clientIp);

        // ========== 3. 继续处理，响应后记录 ==========
        return chain.filter(exchange.mutate().request(mutatedRequest).build())
                .doFinally(signalType -> {
                    long duration = System.currentTimeMillis() - startTime;
                    int statusCode = exchange.getResponse().getStatusCode() != null
                            ? exchange.getResponse().getStatusCode().value()
                            : 0;

                    // 根据耗时和状态码选择日志级别
                    if (statusCode >= 500 || duration > 3000) {
                        log.warn("[Gateway] [请求离开] traceId={}, status={}, duration={}ms ⚠️",
                                finalTraceId, statusCode, duration);
                    } else {
                        log.info("[Gateway] [请求离开] traceId={}, status={}, duration={}ms",
                                finalTraceId, statusCode, duration);
                    }
                });
    }

    @Override
    public int getOrder() {
        // 鉴权之后，其他过滤器之前
        return -50;
    }

    /**
     * 获取客户端真实 IP（考虑反向代理）
     */
    private String getClientIp(ServerHttpRequest request) {
        String ip = request.getHeaders().getFirst("X-Forwarded-For");
        if (ip == null || ip.isEmpty()) {
            ip = request.getHeaders().getFirst("X-Real-IP");
        }
        if (ip == null || ip.isEmpty()) {
            ip = request.getRemoteAddress() != null
                    ? request.getRemoteAddress().getAddress().getHostAddress()
                    : "unknown";
        }
        // X-Forwarded-For 可能包含多个 IP，取第一个
        return ip.split(",")[0].trim();
    }
}
