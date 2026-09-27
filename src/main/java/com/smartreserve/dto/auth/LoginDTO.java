package com.smartreserve.dto.auth;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.io.Serial;
import java.io.Serializable;

/**
 * C端用户登录请求 DTO
 *
 * <p><b>职责</b>：接收手机号 + 验证码登录的参数。</p>
 *
 * <p><b>一、设计决策：为什么用「手机号 + 验证码」而不是「用户名 + 密码」</b></p>
 * <table border="1">
 *   <tr><th>维度</th><th>手机号+验证码（本项目）</th><th>用户名+密码</th></tr>
 *   <tr><td>注册门槛</td><td>✅ 极低，输入手机号即完成注册</td>
 *       <td>❌ 需设置用户名密码，用户流失率高</td></tr>
 *   <tr><td>用户记忆负担</td><td>✅ 无需记忆</td><td>❌ 需记忆，且易复用弱密码</td></tr>
 *   <tr><td>密码泄露风险</td><td>✅ 无密码可泄露</td><td>❌ 撞库风险高</td></tr>
 *   <tr><td>成本</td><td>❌ 每条短信约 0.03~0.05 元</td><td>✅ 零成本</td></tr>
 *   <tr><td>适用场景</td><td>✅ <b>低频/一次性场景</b>（预约正是如此）</td>
 *       <td>✅ 高频场景（如社交、电商）</td></tr>
 * </table>
 * <p><b>关键判断</b>：预约平台的用户是「为了抢一次名额才来」的低频用户，
 * 注册门槛每高一档，转化率就掉一截。短信成本相比流失的用户完全值得。</p>
 *
 * <p><b>二、⚠️ 为什么验证码要限制长度与字符集</b></p>
 * <ul>
 *   <li>{@code @Size(min=4, max=8)}：正常验证码是 6 位，但兼容 4~8 位便于调整策略。
 *       限制长度能挡住「传 10000 位字符串」的 DoS 尝试。</li>
 *   <li>{@code @Pattern(regexp = "^\\d{4,8}$")}：只允许数字。
 *       若不限制，攻击者可以传特殊字符，可能在日志或 SQL 中造成问题。</li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>验证码校验必须在服务端做，且必须一次性使用</b>：
 *       校验成功后立即删除 Redis 中的验证码，
 *       防止「同一个验证码重复使用」（重放攻击）。</li>
 *   <li><b>验证码错误时不能提示「验证码错误」还是「手机号未注册」</b>：
 *       本项目采用「未注册则自动注册」的策略，天然规避了
 *       「通过错误提示枚举已注册手机号」的信息泄露问题。
 *       若业务不允许自动注册，则错误提示必须模糊化。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@Schema(description = "C端用户登录请求")
public class LoginDTO implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 手机号。
     */
    @NotBlank(message = "手机号不能为空")
    @Pattern(regexp = SendVerifyCodeDTO.MOBILE_REGEX, message = "手机号格式不正确")
    @Schema(description = "手机号", example = "13800138001",
            requiredMode = Schema.RequiredMode.REQUIRED)
    private String mobile;

    /**
     * 短信验证码。
     */
    @NotBlank(message = "验证码不能为空")
    @Size(min = 4, max = 8, message = "验证码长度不正确")
    @Pattern(regexp = "^\\d{4,8}$", message = "验证码只能是数字")
    @Schema(description = "短信验证码", example = "123456",
            requiredMode = Schema.RequiredMode.REQUIRED)
    private String verifyCode;

    /**
     * 注册来源渠道（首次登录即注册时使用）。
     * <p>1 小程序 / 2 App / 3 H5。</p>
     */
    @Schema(description = "注册来源：1小程序 2App 3H5", example = "1")
    private Integer registerSource;
}
