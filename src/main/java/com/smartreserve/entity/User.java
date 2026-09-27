package com.smartreserve.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.io.Serial;
import java.time.LocalDateTime;

/**
 * C端用户实体（对应表 t_user）
 *
 * <p><b>职责</b>：承载预约平台 C 端用户的账号与风控信息。</p>
 *
 * <p><b>设计决策一：为什么手机号是唯一登录标识而不是用户名</b></p>
 * <ul>
 *   <li>预约场景的用户是「一次性/低频」的：用户为了抢一次体检名额才来注册。
 *       要求设置用户名+密码会显著抬高注册门槛，直接流失用户。</li>
 *   <li>手机号是通知的必要条件（预约成功、候补递补、场次变更都要发短信），
 *       所以它本来就是必填项，用作登录标识零额外成本。</li>
 * </ul>
 *
 * <p><b>设计决策二：为什么 {@code riskLevel} 放在用户表而不是单独的风控表</b></p>
 * <ul>
 *   <li>风控等级在<b>每次抢票请求</b>中都要读取（判断是否放行），是超高频字段。</li>
 *   <li>放在用户表可以随用户信息一起缓存到 Redis，避免每次请求都多查一张表。</li>
 *   <li>而详细的风控记录（{@code t_user_violation}）是低频的审计数据，单独存表。</li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li>{@code @TableName("t_user")}：显式指定表名。
 *       ⚠️ 不加也能工作（MyBatis-Plus 会按驼峰转下划线推导），
 *       但显式声明更清晰，且类名与表名不一致时必须加。</li>
 *   <li>{@code @EqualsAndHashCode(callSuper = true)}：Lombok 在继承场景下必须显式声明，
 *       否则会报警告且生成的 equals 可能不符合预期（不含父类字段）。</li>
 *   <li>⚠️ <b>密码字段绝不存储明文或 MD5</b>。虽然 C 端用验证码登录，
 *       但若未来支持密码登录，必须用 BCrypt（自带盐值 + 可调计算强度）。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("t_user")
@Schema(description = "C端用户")
public class User extends BaseEntity {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 手机号（登录唯一标识）。
     * <p>⚠️ 唯一索引为 {@code uk_mobile(mobile, deleted)}，
     * 加入 deleted 是为了让「注销后重新注册同一手机号」能够成功。</p>
     */
    @Schema(description = "手机号（登录唯一标识）", example = "13800138000")
    private String mobile;

    /**
     * 昵称。
     */
    @Schema(description = "昵称")
    private String nickname;

    /**
     * 头像地址。
     */
    @Schema(description = "头像地址")
    private String avatarUrl;

    /**
     * 账号状态。
     * <p>1 正常 / 2 冻结 / 3 已注销。</p>
     * <p>⚠️ 用数字码而非枚举字符串，理由见 {@code OrderStatus} 类注释。</p>
     */
    @Schema(description = "账号状态：1正常 2冻结 3已注销", example = "1")
    private Integer status;

    /**
     * 风控等级。
     * <p>0 正常 / 1 观察 / 2 受限 / 3 黑名单。</p>
     * <p>等级 ≥ 2 时抢票接口会拒绝请求。</p>
     */
    @Schema(description = "风控等级：0正常 1观察 2受限 3黑名单", example = "0")
    private Integer riskLevel;

    /**
     * 注册来源渠道。
     * <p>1 小程序 / 2 App / 3 H5。</p>
     * <p>用于分析「哪个渠道的转化率更高」以及「哪个渠道黄牛更多」。</p>
     */
    @Schema(description = "注册来源：1小程序 2App 3H5", example = "1")
    private Integer registerSource;

    /**
     * 最后登录时间。
     * <p>用于「沉睡用户召回」分析与安全审计（异常时间登录检测）。</p>
     */
    @Schema(description = "最后登录时间")
    private LocalDateTime lastLoginTime;
}
