package com.smartreserve.controller.client;

import com.smartreserve.common.annotation.RateLimit;
import com.smartreserve.common.result.Result;
import com.smartreserve.common.util.IpUtil;
import com.smartreserve.dto.auth.LoginDTO;
import com.smartreserve.dto.auth.SendVerifyCodeDTO;
import com.smartreserve.service.AuthService;
import com.smartreserve.vo.auth.LoginVO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * C端鉴权接口
 *
 * <p><b>职责</b>：发送验证码、登录、登出。</p>
 *
 * <p><b>一、⚠️ 为什么这两个接口必须在 JWT 白名单里</b></p>
 * <ul>
 *   <li>「发送验证码」和「登录」是<b>获取 token 的手段</b>，
 *       如果它们自己也需要 token，就成了「鸡生蛋」的死循环。</li>
 *   <li>白名单在 {@code application.yml} 的 {@code biz.jwt.white-list} 中配置，
 *       由 {@code AuthInterceptor} 读取并放行。</li>
 *   <li>⚠️ <b>但「免鉴权」不等于「免防护」</b>：
 *       登录接口是最容易被暴力破解的入口，必须有独立的限流策略。
 *       本项目通过「验证码 60 秒发送间隔 + 运营端失败锁定」两层防护。</li>
 * </ul>
 *
 * <p><b>二、⚠️ 登出接口为什么要传 token</b></p>
 * <ul>
 *   <li>登出的本质是「把当前 token 加入黑名单」，
 *       所以服务端必须知道「是哪个 token」。</li>
 *   <li>两种取法：
 *       <br>① 从 {@code Authorization} 请求头取（本项目）—— 显式，便于调试；
 *       <br>② 从 {@code UserContext} 取 —— 但 UserContext 只存了 userId，
 *       没存 jti，还得再解析一次 token。</li>
 *   <li>⚠️ <b>登出接口必须在白名单里吗？不需要</b>：
 *       它需要 token 才能工作，所以正常走拦截器即可。
 *       拦截器会校验 token 有效性并写入 UserContext，
 *       但黑名单检查会在「拦截器」里做 ——
 *       所以「已登出的 token 再次登出」会被黑名单拦截（返回 401），
 *       这是可接受的（幂等性稍差，但无实际危害）。</li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li>{@code @RequestHeader}：绑定请求头到方法参数。
 *       {@code required = false} 表示可以不传（虽然登出场景下必传，
 *       但设为 false 能让「没传 token」的错误由业务代码给出更友好的提示）。</li>
 *   <li><b>为什么在 Controller 里取 IP 而不是在 Service 里</b>：
 *       Service 层不应该依赖 {@code HttpServletRequest}
 *       （它属于 Web 层，Service 要保持「可被 MQ 消费者 / 定时任务调用」的纯粹性）。
 *       所以在 Controller 取好 IP 再传给 Service。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Validated
@RestController
    // 【这个路径在干嘛】C 端鉴权的三个接口都挂在这个前缀下：/code（发验证码）、/login（登录）、/logout（登出）。
    //   ① ⚠️ 这三个路径必须配在 JWT 白名单里（biz.jwt.white-list），否则会形成「鸡生蛋」死循环：
    //      登录接口本身要求带 token，而 token 又只能靠登录获得 —— 谁都进不来。
    //   ② 白名单是按精确路径配的（/api/auth/**），而不是把整个 /api 放行。
@RequestMapping("/api/auth")
@RequiredArgsConstructor
@Tag(name = "C端-鉴权", description = "验证码发送、登录、登出")
public class AuthController {

    private final AuthService authService;

    /**
     * 发送手机验证码。
     *
     * @param dto     手机号
     * @param request HTTP 请求（用于取客户端 IP）
     * @return 操作结果
     */
    @Operation(summary = "发送验证码",
            description = "向指定手机号发送 6 位数字验证码。"
                    + "⚠️ 同一手机号 60 秒内只能发送一次（保护短信账户余额）")
    // 【这个接口在干嘛】发送短信验证码（本地 mock 模式下验证码直接打进日志，不真发短信）。
    //   ① 为什么用 POST 而不是 GET：它会触发「发短信」这个有副作用的动作，且入参里有手机号（GET 会把手机号留在访问日志和浏览器历史里）；
    //   ② 入参 SendVerifyCodeDTO 上有 @NotBlank + @Pattern 校验手机号格式 ——
    //      两个注解必须成对出现：只写 @Pattern 的话，不传手机号也能通过校验（null 不参与正则匹配）。
    @PostMapping("/code")
    public Result<Void> sendVerifyCode(@Valid @RequestBody SendVerifyCodeDTO dto,
                                       HttpServletRequest request) {
        // 【这行代码在干嘛】取客户端的真实 IP，用于验证码频控与风控记录。
    //   ① 为什么不能直接用 request.getRemoteAddr()：如果前面有 Nginx/网关，拿到的会是代理的 IP（127.0.0.1），
    //      所有用户看起来都是同一个 IP，频控和风控全部失效；
    //   ② 标准做法是依次读 X-Forwarded-For / X-Real-IP 等代理头（本项目已在 nginx 配置里把这两个头透传过来）。
    //   ③ ⚠️ 注意：这些头是客户端可伪造的，只能用于「限流/风控参考」，绝不能用来做安全决策（如判断是否内网）。
        String clientIp = IpUtil.getClientIp(request);

        // ⚠️ 日志里不要打印验证码本身，只记录「谁在什么时候请求了验证码」
        log.info("[发送验证码] mobile={}, ip={}", dto.getMobile(), clientIp);

        authService.sendVerifyCode(dto.getMobile(), clientIp);
        return Result.ok(null, "验证码已发送，请注意查收");
    }

    /**
     * C 端登录（手机号 + 验证码，不存在则自动注册）。
     *
     * @param dto 登录参数
     * @return 登录结果（含 token）
     */
    @Operation(summary = "C端登录",
            description = "手机号 + 验证码登录。⚠️ 手机号不存在时会【自动注册】，"
                    + "响应中的 firstLogin 标识是否为本次注册")
    // 【这个接口在干嘛】手机号 + 验证码登录（首次登录自动注册）。
    //   ① 入参 LoginDTO 校验：手机号格式 + 验证码为 4~8 位数字（@Size + @Pattern 组合）；
    //   ② 为什么要 double 校验（DTO 层 + Service 层的 verifyCode）：DTO 保证格式，Service 保证「值对不对且没过期」，两层职责不同；
    //   ③ 返回 LoginVO 里带 accessToken + 用户信息 + firstLogin 标记（前端据此提示「欢迎，首次登录已自动注册」）。
    @PostMapping("/login")
    public Result<LoginVO> login(@Valid @RequestBody LoginDTO dto) {
        // ⚠️ 日志只打手机号，绝不打验证码
        log.info("[C端登录请求] mobile={}", dto.getMobile());

        LoginVO vo = authService.loginByMobile(dto);

        String message = Boolean.TRUE.equals(vo.getFirstLogin())
                ? "欢迎加入，已为您自动创建账号"
                : "登录成功";
        return Result.ok(vo, message);
    }

    /**
     * 登出。
     *
     * @param authorization 请求头中的 token
     * @return 操作结果
     */
    @Operation(summary = "登出",
            description = "把当前 token 加入黑名单使其立即失效。"
                    + "⚠️ JWT 是无状态的，服务端无法「撤回」token，只能靠黑名单实现登出")
    // 【这个接口在干嘛】登出：把当前 token 的 jti 加入 Redis 黑名单，使它立刻失效。
    //   ① 为什么登出必须由后端处理：JWT 无状态，前端「删掉本地 token」只是让浏览器不再携带它，
    //      那个 token 在服务端看来【依然是合法的】—— 被截获后仍可继续用。所以必须由服务端拉黑。
    //   ② 为什么这个接口也在白名单里：token 可能已经过期，此时仍要能调通登出（幂等），
    //      而且拉黑依赖的是 token 内容本身，不依赖它是否没过期。
    //   ③ ⚠️ 必须限流（2026-10-07 补）：它是白名单接口（匿名可调），且每次调用都会写一条 Redis 记录。
    //      不限制的话，攻击者可高频调用制造大量 Redis key —— 叠加 noeviction 策略就是内存填充 DoS。
    //      （配合 JwtUtil.getJti 的验签修复，构成双保险：验签挡住伪造 token，限流挡住高频刷真 token。）
    @RateLimit(key = "auth:logout", limit = 10, window = 60,
            dimension = RateLimit.Dimension.USER,
            message = "操作过于频繁，请稍后再试")
    @PostMapping("/logout")
    public Result<Void> logout(
            @RequestHeader(value = "Authorization", required = false) String authorization) {

        // 复用 JwtProperties 的解析逻辑（去掉 "Bearer " 前缀）
        String token = resolveToken(authorization);
        authService.logout(token);

        return Result.ok(null, "已退出登录");
    }

    // ==================================================================================
    //  私有辅助方法
    // ==================================================================================

    /**
     * 从请求头解析 token。
     *
     * <p>⚠️ 这里只做「去掉 Bearer 前缀」的简单处理，<b>不做有效性校验</b> ——
     * 有效性校验由拦截器负责（它在 Controller 之前执行）。
     * 职责分离：拦截器管「能不能进来」，Controller 管「进来后干什么」。</p>
     *
     * @param authorization 请求头值
     * @return 纯 token 字符串
     */
    private String resolveToken(String authorization) {
        if (authorization == null) {
            return null;
        }
        // 兼容 "Bearer xxx" 与直接传 "xxx" 两种写法
        if (authorization.startsWith("Bearer ")) {
            return authorization.substring(7).trim();
        }
        return authorization.trim();
    }
}
