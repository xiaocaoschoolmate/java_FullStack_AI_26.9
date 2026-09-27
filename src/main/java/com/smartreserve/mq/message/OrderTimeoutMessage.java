package com.smartreserve.mq.message;

import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serial;
import java.io.Serializable;
import java.time.LocalDateTime;

/**
 * 订单超时取消消息
 *
 * <p><b>职责</b>：延时队列 TTL 到期后投递的消息，触发「超时关闭 + 回补库存 + 触发候补」。</p>
 *
 * <p><b>一、完整的延时触发链路（理解这个才能理解设计意图）</b></p>
 * <pre>
 *   出票成功
 *     ↓ 发送 OrderTimeoutMessage 到 sr.order.exchange (routingKey = order.delay)
 *   sr.order.delay.queue  ← 该队列【没有消费者】，消息在此静置
 *     ↓ 15 分钟后 TTL 到期，成为死信
 *   sr.order.dlx (routingKey = order.timeout)
 *     ↓
 *   sr.order.timeout.queue
 *     ↓
 *   OrderTimeoutConsumer 消费 → 执行超时关闭逻辑
 * </pre>
 *
 * <p><b>二、为什么超时取消还需要「定时任务兜底」（双保险）</b></p>
 * <ul>
 *   <li>延时消息可能丢失：Broker 重启、队列被误删、消息在死信转发时异常。</li>
 *   <li>一旦丢失，订单会<b>永久卡在「待支付」</b>，库存被永久占用 ——
 *       这是不可接受的（场次总共就那么多票）。</li>
 *   <li>所以必须有定时任务每 1 分钟扫一次
 *       {@code status=10 AND expire_time < now()} 的订单作为兜底。</li>
 *   <li><b>双触发不会导致重复处理</b>：因为最终都走订单状态 CAS
 *       （{@code WHERE status = 10}），只有一个能成功。</li>
 * </ul>
 *
 * <p><b>三、为什么消息体要带 {@code quantity} 与 {@code ticketTypeId}</b></p>
 * <ul>
 *   <li>回补库存需要知道「回补哪个票种、回补几张」。</li>
 *   <li>若不带，消费者必须查一次订单表 —— 而订单可能已被其他流程修改。</li>
 *   <li>这两个值在下单后<b>不会变化</b>，是安全的消息快照。</li>
 *   <li>⚠️ 但<b>状态判断仍然必须查最新的订单</b>，
 *       因为消息发送后订单可能已被用户取消（那就不能再重复回补）。</li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>「消息快照」与「实时查询」的分工</b>：
 *       不变的字段走消息快照（省一次查询），
 *       会变的字段（状态）必须实时查询。<b>混淆两者会导致数据错乱。</b></li>
 *   <li><b>{@code @NoArgsConstructor}</b>：Jackson 反序列化必需，缺失会导致消费失败。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@NoArgsConstructor
public class OrderTimeoutMessage implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 订单 ID。
     */
    private Long orderId;

    /**
     * 订单号。
     */
    private String orderNo;

    /**
     * 用户 ID（回补限购额度时需要）。
     */
    private Long userId;

    /**
     * 场次 ID。
     */
    private Long sessionId;

    /**
     * 票种 ID（回补库存时需要）。
     */
    private Long ticketTypeId;

    /**
     * 数量（回补库存时需要）。
     */
    private Integer quantity;

    /**
     * 支付截止时间（消费者可比对，判断消息是否「来得太早」）。
     */
    private LocalDateTime expireTime;

    /**
     * 链路追踪 ID。
     */
    private String traceId;

    /**
     * 消息来源：1 延时消息 / 2 定时兜底任务。
     * <p>用于监控「兜底任务触发了多少次」——若兜底占比很高，
     * 说明延时消息机制有问题，需要排查。</p>
     */
    private Integer source;

    /**
     * 构建消息。
     *
     * @param orderId      订单 ID
     * @param orderNo      订单号
     * @param userId       用户 ID
     * @param sessionId    场次 ID
     * @param ticketTypeId 票种 ID
     * @param quantity     数量
     * @param expireTime   支付截止时间
     * @param traceId      链路追踪 ID
     * @param source       来源（1 延时消息 / 2 定时兜底）
     * @return 超时取消消息
     */
    public static OrderTimeoutMessage of(Long orderId, String orderNo, Long userId,
                                         Long sessionId, Long ticketTypeId, Integer quantity,
                                         LocalDateTime expireTime, String traceId, Integer source) {
        OrderTimeoutMessage message = new OrderTimeoutMessage();
        message.setOrderId(orderId);
        message.setOrderNo(orderNo);
        message.setUserId(userId);
        message.setSessionId(sessionId);
        message.setTicketTypeId(ticketTypeId);
        message.setQuantity(quantity);
        message.setExpireTime(expireTime);
        message.setTraceId(traceId);
        message.setSource(source);
        return message;
    }
}
