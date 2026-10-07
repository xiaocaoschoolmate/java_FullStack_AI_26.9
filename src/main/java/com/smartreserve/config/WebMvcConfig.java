package com.smartreserve.config;

import com.smartreserve.interceptor.AuthInterceptor;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Configuration;
import org.springframework.format.FormatterRegistry;
import org.springframework.format.datetime.standard.DateTimeFormatterRegistrar;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.time.format.DateTimeFormatter;

/**
 * Spring MVC Web 层配置
 *
 * <p><b>职责</b>：定制 CORS 跨域策略、时间参数格式化规则等 Web 层横切能力。</p>
 *
 * <p><b>一、CORS 配置（为什么需要，以及为什么不建议在生产用它）</b></p>
 * <ul>
 *   <li><b>为什么需要</b>：前后端分离时，前端跑在 {@code localhost:5173}（Vite），
 *       后端在 {@code localhost:8080}，浏览器会因「同源策略」拦截请求。
 *       开发期必须开 CORS。</li>
 *   <li><b>为什么生产不建议用</b>：生产环境应该由 <b>Nginx / 网关统一处理跨域</b>
 *       （同域名 + 反向代理，从根上消除跨域），而不是让每个应用自己配。
 *       应用层配 CORS 容易出现「多个服务配置不一致」「通配符配错」等问题。</li>
 *   <li><b>⚠️ {@code allowCredentials=true} 与 {@code allowedOrigins="*"} 不能同时使用</b>：
 *       浏览器规范明确禁止。带 Cookie 的请求必须指定<b>具体域名</b>。
 *       这也是最常见的 CORS 报错原因。</li>
 * </ul>
 *
 * <p><b>二、时间参数格式化（容易被忽略的坑）</b></p>
 * <ul>
 *   <li>{@code JacksonConfig} 只负责 <b>JSON 请求体/响应体</b> 中的时间格式。</li>
 *   <li>但 {@code @RequestParam} 传的时间字符串（如
 *       {@code /api/order/list?startTime=2026-09-01 00:00:00}）走的是
 *       Spring 的 <b>Converter / Formatter</b> 机制，与 Jackson 无关。</li>
 *   <li>因此必须在这里单独注册 {@code DateTimeFormatterRegistrar}，
 *       否则查询参数里的时间会解析失败。</li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li>{@code WebMvcConfigurer} 是 Spring 5 之后推荐的 MVC 定制接口
 *       （替代已过时的 {@code WebMvcConfigurerAdapter}），
 *       它是<b>接口而非抽象类</b>且所有方法都有默认实现，可按需覆盖。</li>
 *   <li>{@code CorsRegistry} 与 {@code @CrossOrigin} 的区别：
 *       前者是全局配置，后者是方法/类级配置。全局配置优先级更低，
 *       方法级配置会覆盖全局配置。</li>
 *   <li>⚠️ 跨域请求中，浏览器会先发一个 <b>OPTIONS 预检请求（Preflight）</b>。
 *       若拦截器（Interceptor）没放行 OPTIONS，预检会失败，导致真正的请求发不出去。
 *       这是「接口在 Postman 里正常、在浏览器里跨域失败」的经典原因。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Configuration
@RequiredArgsConstructor
public class WebMvcConfig implements WebMvcConfigurer {

    private final AuthInterceptor authInterceptor;

    /**
     * 允许跨域的来源（开发期）。生产环境应由网关处理，不在此配置。
     */
    private static final String[] ALLOWED_ORIGIN_PATTERNS = {
            "http://localhost:[*]",   // 本地前端（Vite 默认 5173）
            "http://127.0.0.1:[*]"
    };

    /**
     * 预检请求缓存时间（秒）。缓存后浏览器在有效期内不再重复发送 OPTIONS 请求，
     * 可显著减少跨域场景下的请求数。
     */
    private static final long PREFLIGHT_MAX_AGE = 3600L;

    /**
     * 需要鉴权的路径前缀。
     */
    private static final String AUTH_PATH_PATTERN = "/api/**";

    /**
     * 注册鉴权拦截器。
     *
     * <p><b>为什么用 {@code addPathPatterns("/api/**")} 而不是把所有路径都拦</b>：</p>
     * <ul>
     *   <li>{@code /actuator/**}（监控端点）与 {@code /v3/api-docs/**}（接口文档）
     *       不需要用户身份，拦截它们只会增加无意义的开销，
     *       还会让健康检查因缺少 token 而失败（导致容器被误判为不健康而重启）。</li>
     *   <li>⚠️ 注意：<b>这里只限制「拦截范围」，不配置「白名单」</b>。
     *       白名单由 {@code biz.jwt.white-list} 配置驱动，在
     *       {@link AuthInterceptor#preHandle} 内部判断。
     *       这样做的好处是「改白名单不用改代码、不用重启即可通过配置中心生效」。</li>
     * </ul>
     *
     * <p><b>⚠️ {@code order} 的含义（2026-10-07 订正）</b>：当有多个拦截器时，order 越小越先执行。
     * 本项目只有一个鉴权拦截器，显式设置 order 是为将来新增拦截器预留位次。</p>
     *
     * <p>⚠️ <b>注意：限流不是拦截器，而是 AOP 切面（{@code RateLimitAspect}）。</b>
     * {@code HandlerInterceptor.preHandle} 必定在 Controller 方法之前执行，
     * 而切面正是织入 Controller 方法的 —— 所以<b>鉴权一定先于限流</b>，
     * 无法靠 {@code order} 调换两者顺序。</p>
     *
     * <p>这个顺序是<b>必需的</b>：限流优先按 userId 计数，而 userId 正是本拦截器
     * 写入 {@code UserContext} 的。若鉴权晚于限流，限流取不到 userId，
     * 只能退化成 IP 限流（对共用出口 IP 的正常用户很不友好）。
     * 详见 {@code RateLimitAspect} 的类注释。</p>
     *
     * @param registry 拦截器注册器
     */
    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(authInterceptor)
                // 只拦截 /api/** 下的业务接口
                .addPathPatterns(AUTH_PATH_PATTERN)
                // ⚠️ 订正（2026-10-07）：鉴权【先于】限流执行，不是「限流之后」。
                //    限流是 RateLimitAspect（AOP 切面），而 preHandle 必定早于
                //    Controller 方法（即切面的目标）—— 这个顺序是必需的，
                //    因为限流要按 userId 计数，而 userId 由本拦截器写入 UserContext。
                //    实测：无 token 连打带 @RateLimit 的接口 8 次，全部返回 401 而非限流错误。
                .order(10);

        log.info("[WebMvc] 鉴权拦截器已注册：拦截 {}，白名单由 biz.jwt.white-list 配置驱动",
                AUTH_PATH_PATTERN);
    }

    /**
     * 配置跨域规则。
     *
     * @param registry CORS 注册器
     */
    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/api/**")
                // ⚠️ 用 allowedOriginPatterns 而非 allowedOrigins：
                //    前者支持通配符且能与 allowCredentials=true 共存
                .allowedOriginPatterns(ALLOWED_ORIGIN_PATTERNS)
                .allowedMethods("GET", "POST", "PUT", "DELETE", "OPTIONS")
                .allowedHeaders("*")
                // 暴露给前端的响应头：前端需要读取 traceId 用于问题反馈
                .exposedHeaders("X-Trace-Id")
                // 允许携带 Cookie / Authorization 头
                .allowCredentials(true)
                .maxAge(PREFLIGHT_MAX_AGE);

        log.info("[WebMvc] CORS 已配置：允许来源 {}，映射 /api/**", String.join(", ", ALLOWED_ORIGIN_PATTERNS));
    }

    /**
     * 注册时间参数格式化器。
     *
     * <p>让 {@code @RequestParam LocalDateTime startTime} 能正确解析
     * {@code 2026-09-01 00:00:00} 格式的字符串。</p>
     *
     * @param registry 格式化器注册器
     */
    @Override
    public void addFormatters(FormatterRegistry registry) {
        DateTimeFormatterRegistrar registrar = new DateTimeFormatterRegistrar();
        // 与 JacksonConfig 保持一致的时间格式，避免「JSON 里能传、URL 参数不能传」的困惑
        registrar.setDateTimeFormatter(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        registrar.setDateFormatter(DateTimeFormatter.ofPattern("yyyy-MM-dd"));
        registrar.setTimeFormatter(DateTimeFormatter.ofPattern("HH:mm:ss"));
        registrar.registerFormatters(registry);
    }
}
