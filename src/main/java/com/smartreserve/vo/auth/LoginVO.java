package com.smartreserve.vo.auth;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.io.Serial;
import java.io.Serializable;

/**
 * 登录响应 VO  返回登录成功后的 token 与用户基本信息
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@Schema(description = "登录响应")
public class LoginVO implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 访问令牌（JWT）。
     */
    @Schema(description = "访问令牌（JWT）", example = "eyJhbGciOiJIUzI1NiJ9...")
    private String accessToken;

    /**
     * 令牌类型，固定为 {@code Bearer}。
     * <p>前端请求时放在请求头：{@code Authorization: Bearer <token>}</p>
     */
    @Schema(description = "令牌类型，固定为 Bearer", example = "Bearer")
    private String tokenType = "Bearer";

    /**
     * 有效期（秒，相对值）。
     */
    @Schema(description = "有效期（秒）", example = "7200")
    private Long expireIn;

    /**
     * 过期时间戳（毫秒，绝对值）。
     */
    @Schema(description = "过期时间戳（毫秒）")
    private Long expireAt;

    /**
     * 用户 ID。
     */
    @Schema(description = "用户ID", example = "10001")
    private Long userId;

    /**
     * 昵称。
     */
    @Schema(description = "昵称", example = "测试用户A")
    private String nickname;

    /**
     * 手机号（<b>脱敏后</b>）。
     */
    @Schema(description = "手机号（脱敏）", example = "138****8001")
    private String mobileMasked;

    /**
     * 是否为首次登录（即本次自动注册）。
     * <p>前端据此决定是否展示「欢迎新用户」引导。</p>
     */
    @Schema(description = "是否为首次登录（本次自动注册）")
    private Boolean firstLogin;

    /**
     * 运营账号角色（仅运营端登录时有值）。
     */
    @Schema(description = "角色：1超管 2运营 3客服 4只读（仅运营端）")
    private Integer role;

    /**
     * 运营账号真实姓名（仅运营端登录时有值）。
     */
    @Schema(description = "真实姓名（仅运营端）")
    private String realName;

    /**
     * 手机号脱敏工具方法。
     *
     * <p><b>为什么放在 VO 里而不是工具类</b>：
     * 脱敏规则与「这个 VO 要展示什么」强相关，
     * 放在 VO 里能保证「所有构造该 VO 的地方都用同一套规则」。</p>
     *
     * <p>⚠️ 长度不足 7 位时直接返回原值 —— 防御性处理，
     * 避免 {@code substring} 抛 {@code StringIndexOutOfBoundsException}
     * 导致登录接口整体失败。</p>
     *
     * @param mobile 原始手机号
     * @return 脱敏后的手机号，如 {@code 138****8001}
     */
    public static String maskMobile(String mobile) {
        if (mobile == null || mobile.length() < 7) {
            return mobile;
        }
        return mobile.substring(0, 3) + "****" + mobile.substring(mobile.length() - 4);
    }
}
