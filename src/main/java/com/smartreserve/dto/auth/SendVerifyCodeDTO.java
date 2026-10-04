package com.smartreserve.dto.auth;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import lombok.Data;

import java.io.Serial;
import java.io.Serializable;

/**
 * 发送手机验证码请求 DTO  接收「发送验证码」接口的参数
 *
 *   <li>正则 {@code ^1[3-9]\d{9}$} 的含义：
 *       1 开头 + 第二位 3~9 + 后面 9 位数字 = 中国手机号的标准格式。</li>
 *   恶意输入 -> 缓存穿透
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
