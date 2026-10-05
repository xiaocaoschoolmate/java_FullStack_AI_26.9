package com.smartreserve.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.io.Serial;

/**
 * 用户-场次限购额度实体（对应表 t_user_session_quota）
 *
 * 精确记录「某用户在某场次已占用多少预约额度」，
 * 是限购规则的  数据库侧权威依据
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("t_user_session_quota")
@Schema(description = "用户-场次限购额度")
public class UserSessionQuota extends BaseEntity {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 用户 ID。
     */
    @Schema(description = "用户ID")
    private Long userId;

    /**
     * 场次 ID。
     */
    @Schema(description = "场次ID")
    private Long sessionId;

    /**
     * 已占用数量（<b>包含未支付订单</b>）。
     */
    @Schema(description = "已占用数量（含未支付）", example = "1")
    private Integer usedCount;

    /**
     * 限购上限（下单时从场次/票种规则快照）。
     */
    @Schema(description = "限购上限（快照）", example = "2")
    private Integer limitCount;

    /**
     * 判断是否还有剩余额度。
     *
     * @param quantity 本次预约数量
     * @return true 表示额度充足
     */
    public boolean hasQuotaFor(int quantity) {
        int used = usedCount == null ? 0 : usedCount;
        int limit = limitCount == null ? 0 : limitCount;
        return used + quantity <= limit;
    }
}
