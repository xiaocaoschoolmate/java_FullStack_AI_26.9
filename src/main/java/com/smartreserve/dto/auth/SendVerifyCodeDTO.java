package com.smartreserve.dto.auth;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import lombok.Data;

import java.io.Serial;
import java.io.Serializable;

/**
 * 发送手机验证码请求 DTO
 *
 * <p><b>职责</b>：接收「发送验证码」接口的参数。</p>
 *
 * <p><b>一、⚠️ 为什么必须用正则校验手机号（不能只判非空）</b></p>
 * <ul>
 *   <li>不校验格式的话，攻击者可以传 {@code "1"}、{@code "abc"} 甚至超长字符串。</li>
 *   <li>更严重的是：如果后续用手机号拼接 Redis Key 或 SQL，
 *       恶意输入可能造成<b>缓存穿透</b>（每个畸形手机号都是一个新 Key）或注入风险。</li>
 *   <li>正则 {@code ^1[3-9]\d{9}$} 的含义：
 *       1 开头 + 第二位 3~9 + 后面 9 位数字 = 中国手机号的标准格式。</li>
 * </ul>
 *
 * <p><b>二、正则写在注解里 vs 抽成常量</b></p>
 * <ul>
 *   <li>本项目抽成 {@link #MOBILE_REGEX} 常量，因为同一个正则会被
 *       「发送验证码」和「登录」两个 DTO 复用。</li>
 *   <li>⚠️ 常量必须是 {@code public static final String}：
 *       注解的属性值要求是<b>编译期常量</b>，普通变量会编译报错。</li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li>{@code @Pattern} 是 JSR-380 的正则校验注解，
 *       默认使用 {@code java.util.regex.Pattern} 语法。</li>
 *   <li>{@code regexp} 属性不能为 null，且 {@code null} 值<b>会被视为通过校验</b>
 *       （JSR-380 规范：所有约束注解对 null 都返回 true），
 *       所以必须配合 {@code @NotBlank} 一起使用。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@Schema(description = "发送手机验证码请求")
public class SendVerifyCodeDTO implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 中国手机号正则。
     * <p>⚠️ 必须是编译期常量，否则无法用在注解属性上。</p>
     */
    public static final String MOBILE_REGEX = "^1[3-9]\\d{9}$";

    /**
     * 手机号。
     *
     * <p>⚠️ {@code @NotBlank} 与 {@code @Pattern} 必须<b>成对出现</b>：
     * JSR-380 规定所有约束注解对 {@code null} 都视为通过，
     * 只写 {@code @Pattern} 的话，不传手机号也能通过校验。</p>
     */
    @NotBlank(message = "手机号不能为空")
    @Pattern(regexp = MOBILE_REGEX, message = "手机号格式不正确")
    @Schema(description = "手机号", example = "13800138001",
            requiredMode = Schema.RequiredMode.REQUIRED)
    private String mobile;
}
