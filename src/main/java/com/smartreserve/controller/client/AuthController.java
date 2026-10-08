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
 * C端鉴权接口  发送验证码、登录、登出
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Validated
@RestController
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
    @PostMapping("/code")
    public Result<Void> sendVerifyCode(@Valid @RequestBody SendVerifyCodeDTO dto,
                                       HttpServletRequest request) {
        //获取ip
        String clientIp = IpUtil.getClientIp(request);

        // 日志里不打印验证码本身，只记录「谁在什么时候请求了验证码」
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
            description = "手机号 + 验证码登录。 手机号不存在时会【自动注册】，"
                    + "响应中的 firstLogin 标识是否为本次注册")
    @PostMapping("/login")
    public Result<LoginVO> login(@Valid @RequestBody LoginDTO dto) {
        // 日志只打手机号，绝不打验证码
        log.info("[C端登录请求] mobile={}", dto.getMobile());

        LoginVO vo = authService.loginByMobile(dto);

        String message = Boolean.TRUE.equals(vo.getFirstLogin())
                ? "欢迎加入，已为您自动创建账号"
                : "登录成功";
        return Result.ok(vo, message);
    }

    /**
     * 登出
     *
     * @param authorization 请求头中的 token
     * @return 操作结果
     */
    @Operation(summary = "登出",
            description = "把当前 token 加入黑名单使其立即失效。"
                    + "⚠️ JWT 是无状态的，服务端无法「撤回」token，只能靠黑名单实现登出")
    // 登出：把当前 token 的 jti 加入 Redis 黑名单，使它立刻失效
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
