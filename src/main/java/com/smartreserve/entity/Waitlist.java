package com.smartreserve.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.io.Serial;
import java.time.LocalDateTime;

/**
 * 候补记录实体（对应表 t_waitlist）  记录用户在售罄场次中的候补排队信息，支撑「有人取消则自动递补」
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("t_waitlist")
@Schema(description = "候补记录")
public class Waitlist extends BaseEntity {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 场次 ID。
     */
    @Schema(description = "场次ID")
    private Long sessionId;

    /**
     * 票种 ID。
     */
    @Schema(description = "票种ID")
    private Long ticketTypeId;

    /**
     * 用户 ID。
     */
    @Schema(description = "用户ID")
    private Long userId;

    /**
     * 排队序号（毫秒时间戳，同时作为 Redis ZSet 的 score）。
     * <p>⚠️ 保证「DB 排序结果」与「Redis 出队顺序」完全一致。</p>
     */
    @Schema(description = "排队序号（毫秒时间戳）", example = "1758014400123")
    private Long seq;

    /**
     * 候补状态。
     * <p>1 排队中 / 2 已递补待支付 / 3 已成功 / 4 已过期 / 5 已放弃。</p>
     */
    @Schema(description = "候补状态：1排队中 2已递补待支付 3已成功 4已过期 5已放弃", example = "1")
    private Integer status;

    /**
     * 被递补时的通知时间。
     */
    @Schema(description = "递补通知时间")
    private LocalDateTime notifyTime;

    /**
     * 递补后的支付截止时间。
     * <p>超时则顺延给下一位候补用户。</p>
     */
    @Schema(description = "递补后支付截止时间")
    private LocalDateTime expireTime;

    /**
     * 候补成功时生成的订单号。
     */
    @Schema(description = "候补成功生成的订单号")
    private String orderNo;

    /**
     * 判断候补记录是否仍在有效队列中。
     *
     * @return true 表示仍活跃
     */
    public boolean isActive() {
        return status != null && (status == 1 || status == 2);
    }

    /**
     * 判断递补后是否已超过支付时限。
     *
     * @return true 表示已超时
     */
    public boolean isPromotionExpired() {
        return status != null && status == 2
                && expireTime != null
                && LocalDateTime.now().isAfter(expireTime);
    }
}
