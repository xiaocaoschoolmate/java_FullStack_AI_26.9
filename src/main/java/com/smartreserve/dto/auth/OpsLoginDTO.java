package com.smartreserve.dto.auth;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.io.Serial;
import java.io.Serializable;

/**
 * 运营账号登录请求 DTO  接收运营端「用户名 + 密码」登录的参数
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
