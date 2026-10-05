package com.smartreserve.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.io.Serial;
import java.time.LocalDateTime;

/**
 * C端用户实体（对应表 t_user）  承载预约平台 C 端用户的账号与风控信息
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
