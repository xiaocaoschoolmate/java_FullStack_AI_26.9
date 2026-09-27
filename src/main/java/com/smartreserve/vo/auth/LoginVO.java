package com.smartreserve.vo.auth;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.io.Serial;
import java.io.Serializable;

/**
 * 登录响应 VO
 *
 * <p><b>职责</b>：返回登录成功后的 token 与用户基本信息。</p>
 *
 * <p><b>一、⚠️ 关键设计：token 有效期由服务端返回，前端不要硬编码</b></p>
 * <ul>
 *   <li>{@code expireIn}（秒）由服务端根据 {@code biz.jwt.expire-minutes} 计算。</li>
 *   <li>若前端硬编码「2 小时」，运维把有效期调成 30 分钟后，
 *       前端仍会在 2 小时后才跳登录页 → 用户看到大量 401 错误。</li>
 *   <li><b>原则：任何「策略性数值」都应由服务端下发，前端只做展示。</b>
 *       这与「倒计时秒数由服务端算」是同一个思路。</li>
 * </ul>
 *
 * <p><b>二、为什么返回 {@code expireAt}（绝对时间戳）而不只是 {@code expireIn}</b></p>
 * <ul>
 *   <li>{@code expireIn} 是相对值，前端需要在收到响应时立刻记下当前时间再相加。
 *       若请求耗时较长（如弱网 3 秒），误差会累积。</li>
 *   <li>{@code expireAt} 是绝对值，前端直接与本地时间比较即可。
 *       ⚠️ 但依赖「客户端时钟准确」，所以两个都给，
 *       前端优先用 {@code expireIn}（用 {@code Date.now()} 起算），
 *       时钟偏差大时用 {@code expireAt} 兜底。</li>
 * </ul>
 *
 * <p><b>三、⚠️ 响应中绝不包含什么</b></p>
 * <ul>
 *   <li>❌ 密码哈希（即使不可逆，也给了攻击者离线爆破的机会）</li>
 *   <li>❌ 手机号全量（应脱敏为 {@code 138****8001}）</li>
 *   <li>❌ 内部字段（{@code riskLevel} 等风控信息，
 *       暴露给用户等于告诉黄牛「你被标记了，换个号吧」）</li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>数据脱敏</b>：手机号中间 4 位用 {@code *} 替换。
 *       这是《个人信息保护法》要求的最小必要原则 ——
 *       前端只需要展示「这是哪个号」，不需要完整号码。</li>
 *   <li>{@code tokenType}：OAuth2 规范中的字段，
 *       固定为 {@code "Bearer"}，告知前端在请求头里怎么写。</li>
 * </ul>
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
