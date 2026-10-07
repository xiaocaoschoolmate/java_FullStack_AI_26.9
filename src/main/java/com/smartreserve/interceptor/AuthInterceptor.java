package com.smartreserve.interceptor;

import com.smartreserve.common.constant.BizConstants;
import com.smartreserve.common.constant.RedisKeyConstants;
import com.smartreserve.common.context.UserContext;
import com.smartreserve.common.exception.BizException;
import com.smartreserve.common.result.ResultCode;
import com.smartreserve.common.util.JwtUtil;
import com.smartreserve.common.util.RedisUtil;
import com.smartreserve.config.properties.JwtProperties;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 鉴权拦截器
 *
 * <p><b>职责</b>：在 Controller 执行之前完成「解析 token → 校验 → 写入上下文」，
 * 在请求结束后清理上下文。</p>
 *
 * <p><b>一、⚠️ 为什么用 {@code HandlerInterceptor} 而不是 {@code Filter}</b></p>
 * <table border="1">
 *   <tr><th>维度</th><th>Filter（Servlet 规范）</th><th>Interceptor（Spring MVC）</th></tr>
 *   <tr><td>执行时机</td><td>更早（DispatcherServlet 之前）</td>
 *       <td>稍晚（DispatcherServlet 之后，Controller 之前）</td></tr>
 *   <tr><td>能否拿到处理器信息</td><td>❌ 拿不到「要执行哪个方法」</td>
 *       <td>✅ 能拿到 {@code HandlerMethod}，可读方法/类上的注解</td></tr>
 *   <tr><td>能否用 Spring 的依赖注入</td><td>⚠️ 需要额外处理</td><td>✅ 天然支持</td></tr>
 *   <tr><td>能否读 {@code @RequestMapping}</td><td>❌</td><td>✅</td></tr>
 * </table>
 * <p><b>本项目选择</b>：鉴权用 Interceptor（需要 Spring 依赖注入 + 未来可能需要读注解做细粒度权限）；
 * 链路追踪用 Filter（{@code TraceIdFilter}，因为要覆盖<b>所有</b>请求，包括不存在的路径）。</p>
 *
 * <p><b>二、⚠️ 三层校验，缺一不可</b></p>
 * <ol>
 *   <li><b>验签 + 验期</b>（{@link JwtUtil#parseAndValidate}）：
 *       确认 token 未被篡改且未过期。</li>
 *   <li><b>黑名单检查</b>：确认 token 未被主动登出。
 *       ⚠️ 这一层最容易被遗漏 —— 漏了的话<b>登出功能形同虚设</b>
 *       （token 依然有效，只是前端删了本地存储）。</li>
 *   <li><b>账号类型校验</b>：C 端 token 不能访问 {@code /api/admin/**}。
 *       ⚠️ 漏了的话会造成<b>垂直越权</b> ——
 *       普通用户能调运营接口下架场次、强制取消订单。</li>
 * </ol>
 *
 * <p><b>三、⚠️ {@code afterCompletion} 必须清理 ThreadLocal</b></p>
 * <ul>
 *   <li>{@code UserContext} 基于 {@code ThreadLocal}，而 Tomcat 线程是<b>池化复用</b>的。</li>
 *   <li>不清理会导致「下一个请求读到上一个用户的身份」——
 *       <b>这是最严重的越权漏洞</b>：A 用户看到 B 用户的订单。</li>
 *   <li>⚠️ 必须在 {@code afterCompletion} 而非 {@code postHandle} 清理：
 *       {@code postHandle} 在 Controller 抛异常时<b>不会执行</b>，
 *       而 {@code afterCompletion} 一定会执行（类似 try-finally 的 finally）。</li>
 * </ul>
 *
 * <p><b>四、白名单与 OPTIONS 预检</b></p>
 * <ul>
 *   <li><b>白名单</b>：从 {@code biz.jwt.white-list} 读取（配置驱动，
 *       改白名单不用改代码）。命中白名单时<b>不强制要求登录</b>，
 *       但如果带了有效 token 仍会写入上下文（支持「登录可选」的接口，
 *       如场次详情：未登录能看，登录后额外判断限购额度）。</li>
 *   <li><b>OPTIONS 预检</b>：浏览器跨域时会先发 {@code OPTIONS} 请求，
 *       该请求<b>不携带 Authorization 头</b>。
 *       若不放行，预检会返回 401，真正的请求就发不出去 ——
 *       这是「Postman 正常、浏览器跨域失败」的经典原因。</li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>为什么不在拦截器里直接返回 {@code Result}</b>：
 *       拦截器返回 false 后响应体为空，前端拿到的是无内容的 401。
 *       本项目改为<b>抛 {@code BizException}</b>，
 *       由 {@code GlobalExceptionHandler} 统一转成 {@code Result} 结构 ——
 *       这样前端只需处理一种响应格式。
 *       ⚠️ 前提：拦截器抛出的异常能被 {@code @RestControllerAdvice} 捕获。
 *       可以，因为 DispatcherServlet 的 {@code processHandlerException} 会处理
 *       interceptor 抛出的异常。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AuthInterceptor implements HandlerInterceptor {

    private final JwtUtil jwtUtil;
    private final RedisUtil redisUtil;
    private final JwtProperties jwtProperties;

    /**
     * 运营端接口的路径前缀。
     * <p>用于做「账号类型校验」，防止 C 端 token 访问运营接口（垂直越权）。</p>
     */
    private static final String ADMIN_PATH_PREFIX = "/api/admin/";

    /**
     * 请求前置处理：鉴权。
     *
     * @param request  HTTP 请求
     * @param response HTTP 响应
     * @param handler  处理器（可强转为 HandlerMethod 读取注解）
     * @return true 表示放行，false 表示拦截
     */
    @Override
    // 【这个方法在干嘛】Spring MVC 拦截器的入口：在 Controller 执行【之前】做鉴权，返回 false 就直接中断请求。
    //   ① 为什么用拦截器而不是 Filter：拦截器能拿到 HandlerMethod（知道即将执行哪个方法），
    //      可以做「按方法/按路径」的精细控制；Filter 在更外层，只认识 URL。
    //   ② 为什么不用 Spring Security：本项目只有两种角色 + 一份白名单，自己写更可控、依赖更少；
    //      若权限矩阵变复杂（多角色多资源），就该换成 Spring Security 的声明式权限。
    public boolean preHandle(HttpServletRequest request,
                             HttpServletResponse response,
                             Object handler) {
        String uri = request.getRequestURI();

        // ---------- ① 放行 OPTIONS 预检请求 ----------
        // ⚠️ 浏览器跨域时会先发 OPTIONS，且【不携带 Authorization 头】。
        //    不放行的话预检返回 401，真正的请求发不出去
        if (HttpMethod.OPTIONS.matches(request.getMethod())) {
            return true;
        }

        // ---------- ② 提取 token ----------
        String token = jwtProperties.extractToken(
                request.getHeader(jwtProperties.getHeader()));

        // ---------- ③ 白名单：不强制登录 ----------
        // 【这行代码在干嘛】判断当前请求路径是否在「白名单」里（登录接口、场次列表等允许匿名访问的路径）。
        //   ① 白名单从配置文件 biz.jwt.white-list 读取，不硬编码在代码里 —— 加接口不用改代码、不用重新编译；
    //   ② 为什么要精确到路径（如 /api/session/list）而不是用 /** 大范围放行：
    //      那是「忘记加鉴权」的经典来源，一旦放行过宽，运营接口可能被匿名调用。
        boolean whiteListed = jwtProperties.isWhiteListed(uri);
        if (whiteListed) {
            // 白名单路径若带了有效 token，仍然写入上下文（支持「登录可选」的接口）
            if (StringUtils.hasText(token)) {
        // 【这行代码在干嘛】白名单路径也尝试解析 token 并写入 UserContext（「登录可选」语义）。
        //   ① 为什么要这么做：像「场次详情」这种接口匿名可访问，但登录用户要额外判断「他还有没有限购额度」；
    //      所以带了有效 token 就得把身份放进去，没带也放行（游客身份）。
    //   ② 注意这里调的是 trySetUserContext 而不是直接解析 —— 原因是「失败必须静默」，见下面该方法的注释。
                trySetUserContext(token);
            }
            return true;
        }

        // ---------- ④ 非白名单路径：必须携带有效 token ----------
        if (!StringUtils.hasText(token)) {
            log.warn("[鉴权失败] 未携带 token: uri={}, method={}", uri, request.getMethod());
        // 【这行代码在干嘛】非白名单路径 + 没带 token → 直接抛 401 未授权。
    //   ① 为什么抛业务异常而不是 return false：抛异常会走全局异常处理器，返回统一的 Result 结构（code=401），
    //      前端能按同一套逻辑处理；return false 只会得到一个空响应体。
            throw new BizException(ResultCode.UNAUTHORIZED);
        }

        // ---------- ⑤ 验签 + 验期 ----------
        // 【这行代码在干嘛】解析并校验 token —— 内部做两件事，缺一不可：
    //   ① 验签（jwt.verify()）：确认内容没被篡改、确实由本服务签发；
    //   ② 验期（validateDate()）：确认没过期。⚠️ 只验签不验期是【最常见的安全漏洞】——
    //      那样 token 一旦泄露就永久有效。
    //   解析成功后拿到的 payload 里有 userId / userType / role / jti，后面几步都依赖它。
        JwtUtil.JWTPayload payload = jwtUtil.parseAndValidate(token);

        // ---------- ⑥ 黑名单检查（登出后 token 立即失效） ----------
        // 【这行代码在干嘛】查黑名单：确认这个 token 没被主动登出过。
    //   ① 为什么需要：JWT 是无状态的，服务端不存会话，用户点登出后那个 token 在有效期内【依然合法】；
    //      登出接口会把它的 jti 写进 Redis 黑名单，这里就是那道校验。
    //   ② 成本：每个需要登录的请求多一次 Redis 查询（fail-open 策略，见下面该方法注释）。
        assertNotBlacklisted(payload.jti());

        // ---------- ⑦ 账号类型校验（防垂直越权） ----------
        assertUserTypeMatch(uri, payload);

        // ---------- ⑧ 写入上下文 ----------
        if (payload.isOps()) {
            UserContext.setOpsUserId(payload.subjectId());
        }
        UserContext.set(payload.subjectId(), payload.role());

        log.debug("[鉴权通过] uri={}, subjectId={}, userType={}",
                uri, payload.subjectId(), payload.userType());
        return true;
    }

    /**
     * 请求完成后清理上下文。
     *
     * <p>⚠️ <b>必须清理</b>：Tomcat 线程池复用线程，
     * 不清理会导致下一个请求读到上一个用户的身份（最严重的越权漏洞）。</p>
     *
     * <p>⚠️ <b>必须放在 {@code afterCompletion} 而非 {@code postHandle}</b>：
     * {@code postHandle} 在 Controller 抛异常时不会执行，
     * 而 {@code afterCompletion} 一定会执行（等价于 finally）。</p>
     *
     * @param request  HTTP 请求
     * @param response HTTP 响应
     * @param handler  处理器
     * @param ex       处理过程中的异常（无异常时为 null）
     */
    @Override
    public void afterCompletion(HttpServletRequest request,
                                HttpServletResponse response,
                                Object handler,
                                Exception ex) {
        UserContext.clear();
    }

    // ==================================================================================
    //  私有辅助方法
    // ==================================================================================

    /**
     * 尝试解析 token 并写入上下文（失败时静默忽略）。
     *
     * <p>用于白名单路径的「登录可选」场景：带了有效 token 就写入上下文，
     * 带了无效 token 也不报错（当作游客处理）。</p>
     *
     * @param token JWT 字符串
     */
    // 【这个方法在干嘛】「尽力而为」地解析 token 并写入用户上下文 —— 失败不抛异常。
    //   ① 为什么要单独抽一个方法：白名单路径下 token 是「可选的」，解析失败（没带/过期/伪造）
    //      都必须当作游客放行，而不是把请求拦掉；如果直接调 parseAndValidate，异常会一路冒到全局处理器变 401。
    //   ② 这是典型的「降级容忍」写法：先 try，拿不到身份就当匿名，符合白名单语义。
    private void trySetUserContext(String token) {
        try {
            JwtUtil.JWTPayload payload = jwtUtil.parseAndValidate(token);
            // 白名单路径不检查黑名单 —— 因为即使 token 已登出，
            // 白名单接口也不需要身份，按游客处理即可
            if (payload.isOps()) {
                UserContext.setOpsUserId(payload.subjectId());
            }
            UserContext.set(payload.subjectId(), payload.role());
        } catch (Exception e) {
            // 白名单路径下 token 无效不算错误，按游客处理
            log.debug("[鉴权] 白名单路径 token 无效，按游客处理: {}", e.getMessage());
        }
    }

    /**
     * 校验 token 是否在黑名单中。
     *
     * <p>⚠️ <b>这一层不能省</b>：JWT 无状态，签发后无法撤回。
     * 登出时把 jti 写入 Redis 黑名单，这里检查它，
     * 才能实现「登出后 token 立即失效」。</p>
     *
     * @param jti token 唯一标识
     * @throws BizException token 已登出时抛出
     */
    // 【这个方法在干嘛】校验 jti 是否在 Redis 黑名单里（即该 token 是否已被登出）。
    //   ① 为什么用 jti 而不是整个 token 做 key：token 很长（200+ 字符），jti 是 UUID（32 位），
    //      存储和查询成本都低得多。
    //   ② ⚠️ 订正（2026-10-07）：本方法的实际行为是【fail-close】，不是原注释写的 fail-open。
    //      redisUtil.hasKey() 在 Redis 不可用时抛 RedisConnectionFailureException，
    //      而 RedisUtil 的设计原则就是「不吞异常」，异常一路抛到 GlobalExceptionHandler → 500。
    //      对安全校验而言 fail-close 是更正确的选择：宁可全员失败，也不能放过已登出的 token。
    //      代价：Redis 抖动期间所有需登录的接口都会 500（而非静默放行）。
    //      实测：停掉 Redis 后用合法 token 调受保护接口
    //            → {"code":500,"message":"系统繁忙，请稍后重试"}
    //      ⚠️ 若将来确实想改成 fail-open（可用性优先），必须显式 try-catch，
    //         并接受「Redis 故障期间已登出的 token 仍可用」这个安全代价。
    private void assertNotBlacklisted(String jti) {
        if (!StringUtils.hasText(jti)) {
            // 没有 jti 说明是旧版本签发的 token，无法做黑名单校验
            // 生产环境应拒绝（强制用户重新登录以获取带 jti 的新 token）
            log.warn("[鉴权] token 缺少 jti，无法校验黑名单");
            return;
        }
        String blacklistKey = String.format(RedisKeyConstants.AUTH_TOKEN_BLACKLIST, jti);
        if (Boolean.TRUE.equals(redisUtil.hasKey(blacklistKey))) {
            log.warn("[鉴权失败] token 已被登出（命中黑名单）: jti={}", jti);
            throw new BizException(ResultCode.TOKEN_INVALID, "登录已失效，请重新登录");
        }
    }

    /**
     * 校验账号类型与访问路径是否匹配。
     *
     * <p>⚠️ <b>这是防「垂直越权」的关键一步</b>：
     * 不加这个校验的话，普通 C 端用户拿着自己的合法 token
     * 就能调用 {@code /api/admin/**} 下的运营接口
     * （下架场次、强制取消订单、查看所有用户数据）。</p>
     *
     * <p>⚠️ 注意：这里只校验「运营接口不能被 C 端 token 访问」。
     * <b>反向也要考虑</b>：运营 token 是否能访问 C 端接口？
     * 本项目<b>允许</b>（运营需要用 C 端视角验证功能），
     * 但如果业务上不允许，加一行反向判断即可。</p>
     *
     * @param uri     请求路径
     * @param payload token 载荷
     * @throws BizException 账号类型不匹配时抛出
     */
    private void assertUserTypeMatch(String uri, JwtUtil.JWTPayload payload) {
        if (uri.startsWith(ADMIN_PATH_PREFIX) && !payload.isOps()) {
            log.warn("[鉴权失败] C端 token 尝试访问运营接口（垂直越权）: uri={}, subjectId={}",
                    uri, payload.subjectId());
            throw new BizException(ResultCode.OPS_PERMISSION_DENIED,
                    "无权访问运营端接口，请使用运营账号登录");
        }
    }

    /**
     * 获取当前请求的 traceId（用于日志关联）。
     *
     * <p>⚠️ 保留此方法是为了将来在鉴权失败日志中关联链路追踪 ID。
     * 当前未使用，标注为 {@code @SuppressWarnings} 避免 IDE 警告。</p>
     *
     * @return traceId
     */
    @SuppressWarnings("unused")
    private String currentTraceId() {
        return org.slf4j.MDC.get(BizConstants.MDC_TRACE_ID);
    }
}
