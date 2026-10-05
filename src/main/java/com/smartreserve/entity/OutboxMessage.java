package com.smartreserve.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.io.Serial;
import java.time.LocalDateTime;

/**
 * 本地消息表实体（对应表 t_outbox_message）—— 最终一致性的基石
 *
 * 把「业务数据变更」与「消息发送」绑定在同一个本地事务中，
 * 由独立线程可靠投递，实现「至少一次投递 + 消费者幂等 = 最终一致」
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("t_outbox_message")
@Schema(description = "本地消息表（Outbox）")
public class OutboxMessage extends BaseEntity {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 业务类型。如 {@code ORDER_ISSUE} / {@code ORDER_DELAY}。
     */
    @Schema(description = "业务类型", example = "ORDER_ISSUE")
    private String bizType;

    /**
     * 业务主键（通常是订单 ID）。
     */
    @Schema(description = "业务主键")
    private Long bizId;

    /**
     * 目标交换机。
     */
    @Schema(description = "目标交换机")
    private String exchange;

    /**
     * 路由键。
     */
    @Schema(description = "路由键", example = "order.issue")
    private String routingKey;

    /**
     * 消息体（JSON）。
     */
    @Schema(description = "消息体（JSON）")
    private String payload;

    /**
     * 投递状态。0 待投递 / 1 已投递 / 2 已消费 / 3 投递失败。
     */
    @Schema(description = "投递状态：0待投递 1已投递 2已消费 3投递失败", example = "0")
    private Integer status;

    /**
     * 已重试次数。
     */
    @Schema(description = "已重试次数", example = "0")
    private Integer retryCount;

    /**
     * 下次重试时间（指数退避计算得出）。
     */
    @Schema(description = "下次重试时间")
    private LocalDateTime nextRetryTime;

    /**
     * 最后一次失败原因。
     */
    @Schema(description = "最后一次失败原因")
    private String lastError;

    /**
     * 判断是否已达到最大重试次数。
     *
     * @param maxRetry 最大重试次数
     * @return true 表示应转人工处理
     */
    public boolean exceedMaxRetry(int maxRetry) {
        return retryCount != null && retryCount >= maxRetry;
    }
}
