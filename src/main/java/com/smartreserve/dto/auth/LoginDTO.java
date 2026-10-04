package com.smartreserve.dto.auth;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.io.Serial;
import java.io.Serializable;

/**
 * C端用户登录请求 DTO  接收手机号 + 验证码登录的参数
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
