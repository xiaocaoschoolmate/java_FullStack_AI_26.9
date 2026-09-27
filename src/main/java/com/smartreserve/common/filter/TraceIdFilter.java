package com.smartreserve.common.filter;

import com.smartreserve.common.constant.BizConstants;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;

/**
 * 链路追踪过滤器
 *
 * <p><b>职责</b>：为每个 HTTP 请求生成（或透传）唯一 traceId 并写入 MDC，
 * 使该请求产生的所有日志都能通过 traceId 串起来。</p>
 *
 * <p><b>为什么需要它（解决什么真实问题）</b></p>
 * <ul>
 *   <li><b>问题</b>：高并发下日志是交叉写入的。用户反馈「我抢票失败了」，
 *       运维在日志里搜「库存不足」，可能搜出上百条，无法判断哪条是这个用户的。</li>
 *   <li><b>解法</b>：给每个请求一个唯一 ID 写进日志。
 *       用户截图里的 traceId 直接丢进日志系统，一次检索就能还原完整链路。</li>
 *   <li><b>进一步</b>：traceId 还会被塞进 MQ 消息头，
 *       这样「HTTP 请求 → 异步出票消费者」的完整链路也能串起来。</li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>{@code OncePerRequestFilter}</b>：Spring 提供的基类，
 *       保证 Filter 在「请求转发（forward）/ 包含（include）」时<b>只执行一次</b>。
 *       直接实现 {@code Filter} 接口在转发场景下会被重复执行，导致 traceId 被覆盖。</li>
 *   <li><b>{@code @Order(Ordered.HIGHEST_PRECEDENCE)}</b>：把优先级设为最高，
 *       确保它是最先执行的 Filter —— 否则前面的 Filter 打的日志没有 traceId。</li>
 *   <li><b>MDC 基于 ThreadLocal</b>：⚠️ 这就是为什么必须在 {@code finally} 中
 *       {@code MDC.clear()}。Tomcat 的线程是<b>池化复用</b>的，
 *       不清除会导致「下一个请求复用了上一个请求的 traceId」，日志彻底错乱。
 *       这是 Filter 中最经典的内存泄漏 / 数据污染陷阱。</li>
 *   <li><b>{@code UUID.randomUUID()}</b> 生成 32 位十六进制串，
 *       碰撞概率可忽略；生产可换成雪花 ID 或 SkyWalking 的 traceId。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class TraceIdFilter extends OncePerRequestFilter {

    /**
     * traceId 最大长度，防止恶意传入超长头导致日志膨胀
     */
    private static final int MAX_TRACE_ID_LENGTH = 64;

    /**
     * 过滤器核心逻辑。
     *
     * @param request     HTTP 请求
     * @param response    HTTP 响应
     * @param filterChain 过滤器链
     * @throws ServletException Servlet 异常
     * @throws IOException      IO 异常
     */
    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        long startTime = System.currentTimeMillis();
        String traceId = resolveTraceId(request);
        try {
            // 写入 MDC，后续所有 log.xxx() 都会自动带上该 traceId（见 logback-spring.xml 的 %X{traceId}）
            MDC.put(BizConstants.MDC_TRACE_ID, traceId);
            // 回写响应头，方便前端在控制台直接看到，也便于网关日志关联
            response.setHeader(BizConstants.HEADER_TRACE_ID, traceId);

            filterChain.doFilter(request, response);
        } finally {
            // ⚠️ 必须清理！Tomcat 线程池复用线程，不清理会污染下一个请求
            long cost = System.currentTimeMillis() - startTime;
            // 记录慢请求（阈值可按压测结果调整），用于定位性能瓶颈
            if (cost > 1000) {
                log.warn("[慢请求] uri={}, method={}, cost={}ms",
                        request.getRequestURI(), request.getMethod(), cost);
            }
            MDC.clear();
        }
    }

    /**
     * 解析 traceId：优先使用上游（网关 / 上游服务）透传的值，否则新生成。
     *
     * <p><b>为什么要「优先透传」而不是「总是新生成」</b>：
     * 在「网关 → 应用」或「应用 A → 应用 B」的调用链中，
     * 若每层都新生成 traceId，就无法把整条调用链串起来，失去了追踪的意义。</p>
     *
     * @param request HTTP 请求
     * @return traceId
     */
    private String resolveTraceId(HttpServletRequest request) {
        String traceId = request.getHeader(BizConstants.HEADER_TRACE_ID);
        if (StringUtils.hasText(traceId)) {
            // 防御性处理：截断超长值，避免日志被恶意撑爆
            return traceId.length() > MAX_TRACE_ID_LENGTH
                    ? traceId.substring(0, MAX_TRACE_ID_LENGTH)
                    : traceId;
        }
        // 去掉 UUID 中的横线，得到 32 位紧凑串（日志里更省空间）
        return UUID.randomUUID().toString().replace("-", "");
    }

    /**
     * 是否跳过该过滤器。
     *
     * <p>对静态资源与健康检查不生成 traceId，减少无意义的日志噪音。</p>
     *
     * @param request HTTP 请求
     * @return true 表示跳过
     */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String uri = request.getRequestURI();
        return uri.startsWith("/actuator") || uri.startsWith("/favicon.ico");
    }
}
