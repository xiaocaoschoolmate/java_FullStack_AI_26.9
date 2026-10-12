package com.smartreserve.service;

import com.smartreserve.entity.OutboxMessage;
import com.smartreserve.entity.ReservationOrder;
import com.smartreserve.entity.SessionInfo;
import com.smartreserve.entity.TicketType;

/**
 * 订单持久化服务
 *
 * @author smart-reserve
 * @since 1.0.0
 */
public interface OrderPersistenceService {

    /**
     * 在<b>同一个事务</b>中保存订单与出票消息（Outbox）。
     *
     * @param userId       用户 ID
     * @param session      场次实体
     * @param ticketType   票种实体
     * @param quantity     数量
     * @param requestId    幂等号
     * @param traceId      链路追踪 ID
     * @return 落库后的订单实体（含生成的雪花 ID）
     */
    ReservationOrder saveOrderWithIssueMessage(Long userId, SessionInfo session,
                                               TicketType ticketType, Integer quantity,
                                               String requestId, String traceId);

    /**
     * 写入一条 Outbox 消息（参与调用方的事务）。
     *
     * @param bizType    业务类型
     * @param bizId      业务主键
     * @param exchange   目标交换机
     * @param routingKey 路由键
     * @param payload    消息体 JSON
     * @param traceId    链路追踪 ID
     * @return 写入的 Outbox 记录
     */
    OutboxMessage saveOutboxMessage(String bizType, Long bizId, String exchange,
                                    String routingKey, String payload, String traceId);
}
