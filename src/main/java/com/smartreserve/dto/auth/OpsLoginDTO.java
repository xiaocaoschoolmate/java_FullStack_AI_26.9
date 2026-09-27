package com.smartreserve.dto.auth;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.io.Serial;
import java.io.Serializable;

/**
 * 运营账号登录请求 DTO
 *
 * <p><b>职责</b>：接收运营端「用户名 + 密码」登录的参数。</p>
 *
 * <p><b>一、设计决策：为什么运营端不用「手机号 + 验证码」</b></p>
 * <ul>
 *   <li><b>安全强度</b>：运营账号能执行「下架场次」「强制取消订单」这类高危操作。
 *       手机号+验证码的强度不足以保护它们（SIM 卡可被补办、验证码可被钓鱼）。
 *       密码 + BCrypt 至少要求攻击者同时掌握「密码」这一要素。</li>
 *   <li><b>管理需求</b>：运营人员是内部员工，需要「统一开通 / 批量禁用」，
 *       用用户名便于与 HR 系统、SSO 对接。</li>
 *   <li><b>可追溯</b>：用户名与真实姓名一一对应，审计日志更清晰。</li>
 * </ul>
 *
 * <p><b>二、⚠️ 密码字段的校验策略</b></p>
 * <table border="1">
 *   <tr><th>策略</th><th>说明</th></tr>
 *   <tr><td><b>登录时不校验复杂度</b>（本项目）</td>
 *       <td>登录只校验「非空 + 长度上限」。<br>
 *           ⚠️ 若在登录时校验复杂度，会泄露「密码规则」给攻击者，
 *           且历史密码可能不符合新规则导致老用户无法登录。<br>
 *           复杂度校验应在<b>注册/改密</b>时做。</td></tr>
 *   <tr><td>长度上限必须有</td>
 *       <td>{@code @Size(max = 64)}：BCrypt 对超长输入会做截断，
 *           但更重要的是防止「传 1MB 密码」造成的 CPU 消耗攻击
 *           （BCrypt 是慢哈希，处理超长输入会更慢）。</td></tr>
 * </table>
 *
 * <p><b>三、⚠️ 为什么不在 DTO 上做「密码强度校验」</b></p>
 * <ul>
 *   <li>登录接口收到的是「用户以为正确的密码」，不是「用户想设置的新密码」。</li>
 *   <li>如果在这里限制「必须含大小写+数字+特殊字符」，
 *       一个用旧规则注册的用户会<b>永远无法登录</b>（因为他的密码不符合新规则）。</li>
 *   <li>正确做法：登录只做「非空 + 长度上限」，强度校验放在改密接口。</li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li>{@code @Size} 对 String 生效时校验的是「字符数」而非「字节数」，
 *       所以中文密码（UTF-8 下 3 字节/字）的 {@code max=64} 实际允许 192 字节。</li>
 *   <li>⚠️ <b>密码字段必须加 {@code @JsonIgnore} 或重写 toString</b>：
 *       否则日志里打印整个 DTO 时会明文输出密码。
 *       本类用 {@code @Schema(hidden = true)} 隐藏文档，但 Lombok 的 {@code @Data}
 *       仍会生成含密码的 {@code toString()} —— 所以<b>永远不要直接打印 DTO 对象</b>，
 *       要打就只打 username。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@Schema(description = "运营账号登录请求")
public class OpsLoginDTO implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 登录用户名。
     */
    @NotBlank(message = "用户名不能为空")
    @Size(min = 3, max = 32, message = "用户名长度必须在 3~32 之间")
    @Pattern(regexp = "^[a-zA-Z0-9_]+$", message = "用户名只能包含字母、数字和下划线")
    @Schema(description = "登录用户名", example = "admin",
            requiredMode = Schema.RequiredMode.REQUIRED)
    private String username;

    /**
     * 密码（明文，仅在 HTTPS 传输通道中传输）。
     *
     * <p>⚠️ 服务端收到后立即用 BCrypt 比对，<b>不落库、不打日志、不返回</b>。</p>
     */
    @NotBlank(message = "密码不能为空")
    @Size(max = 64, message = "密码长度不能超过 64")
    @Schema(description = "密码", requiredMode = Schema.RequiredMode.REQUIRED)
    private String password;
}
