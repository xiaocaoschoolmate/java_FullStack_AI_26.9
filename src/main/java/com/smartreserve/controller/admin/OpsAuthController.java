package com.smartreserve.controller.admin;

import com.smartreserve.common.result.Result;
import com.smartreserve.dto.auth.OpsLoginDTO;
import com.smartreserve.service.AuthService;
import com.smartreserve.vo.auth.LoginVO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 运营端鉴权接口  运营账号登录
 *
 * <p><b>职责</b>：。</p>
 *
 * <p><b>一、⚠️ 为什么运营端登录路径是 {@code /api/admin/auth/login} 而不是 {@code /api/auth/ops-login}</b></p>
 * <table border="1">
 *   <tr><th>方案</th><th>优点</th><th>缺点</th></tr>
 *   <tr><td>{@code /api/auth/ops-login}</td>
 *       <td>都在 auth 命名空间下，便于查找</td>
 *       <td>❌ 网关无法用「路径前缀」做统一防护（如只允许内网访问 admin 接口）</td></tr>
 *   <tr><td><b>{@code /api/admin/auth/login}（本项目）</b></td>
 *       <td>✅ 所有运营接口统一 {@code /api/admin/**} 前缀，
 *           网关可一条规则完成「IP 白名单 + 更强限流 + 独立日志」</td>
 *       <td>路径稍长</td></tr>
 * </table>
 * <p><b>结论</b>：按「访问者身份」划分路径前缀，比按「功能」划分更利于统一防护。
 * 这是「安全边界优先」的设计取向。</p>
 *
 * <p><b>二、⚠️ 运营端登录的防护要点（比 C 端更严格）</b></p>
 * <ol>
 *   <li><b>失败锁定</b>：连续 5 次失败锁定 15 分钟。
 *       ⚠️ 按<b>用户名</b>而非 IP 计数 —— 按 IP 会被「分布式 IP 爆破」绕过。</li>
 *   <li><b>错误提示模糊化</b>：「账号不存在」与「密码错误」返回同一个错误码，
 *       防止攻击者先枚举出有效用户名再针对性爆破。</li>
 *   <li><b>生产环境应叠加 IP 白名单</b>：运营系统通常只允许公司内网访问，
 *       在网关层限制来源 IP 能从根上消除绝大部分攻击面。</li>
 *   <li><b>⚠️ 建议接入 MFA</b>：运营账号权限高，仅靠密码仍显薄弱。
 *       生产环境应加「密码 + 动态口令」双因素。</li>
 * </ol>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>接口在 Swagger 中分组展示</b>：本类路径匹配 {@code /api/admin/**}，
 *       会被 {@code OpenApiConfig} 归入「运营后台」分组。</li>
 *   <li>⚠️ <b>密码绝不能出现在日志中</b>：
 *       本类只打印 username，绝不打印 dto 对象
 *       （Lombok 的 {@code @Data} 生成的 {@code toString()} 会包含密码字段）。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Validated
@RestController
    // 【这个类在干嘛】运营端登录入口（用户名 + 密码），成功后签发 userType=2 的运营端 token。
    //   ① ⚠️ 这个路径必须配在 JWT 白名单里（biz.jwt.white-list 的 /api/admin/auth/**）——
    //      漏配的后果是整个运营后台都进不去，而且报错是「401 未登录」，
    //      很容易被误判成账号密码问题（人容易反复试密码，而不是去看白名单）。
    //   ② 与 C 端 /api/auth 分开的原因：凭据类型完全不同（C 端手机号+验证码，运营端用户名+密码）。
@RequestMapping("/api/admin/auth")
@RequiredArgsConstructor
@Tag(name = "运营端-鉴权", description = "运营账号登录")
public class OpsAuthController {

    private final AuthService authService;

    /**
     * 运营账号登录。
     *
     * @param dto 登录参数
     * @return 登录结果（含 token 与角色）
     */
    @Operation(summary = "运营登录",
            description = "用户名 + 密码登录。⚠️ 连续失败 5 次将锁定账号 15 分钟（防暴力破解）")
    // 【这个接口在干嘛】运营账号登录。
    //   ① 密码用 BCrypt 校验，不是明文比对、也不是 MD5：
    //      BCrypt 自带随机盐 + 计算成本可调，即使数据库被拖走也难以反推原文；
    //      而 MD5 已被彩虹表攻破，且相同密码的哈希值相同 —— 一眼就能看出谁和谁用同一个密码。
    //   ② 返回的 LoginVO 里带 role（1~4 的运营角色码），前端据此控制菜单可见性；
    //      但要注意：真正的权限校验必须在后端做，前端隐藏菜单只是体验优化，不构成安全边界。
    //   ③ 登录失败计数与账号锁定在 Service 层实现（15 分钟内失败 5 次锁定），Controller 保持薄。
    @PostMapping("/login")
    public Result<LoginVO> login(@Valid @RequestBody OpsLoginDTO dto) {
        // ⚠️ 只打印 username，绝不打印 dto 对象或 password 字段
        log.info("[运营登录请求] username={}", dto.getUsername());

        LoginVO vo = authService.opsLogin(dto);
        return Result.ok(vo, "登录成功");
    }
}
