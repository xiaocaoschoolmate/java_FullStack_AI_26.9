package com.smartreserve.mq.message;

import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serial;
import java.io.Serializable;
import java.time.LocalDateTime;

/**
 * 异步出票消息
 *
 * <p><b>职责</b>：抢票接口 → MQ 消费者 的消息载体，触发「扣减 DB 库存 + 生成票号」。</p>
 *
 * <p><b>一、为什么出票要异步（这是「高并发」的核心设计）</b></p>
 * <table border="1">
 *   <tr><th>环节</th><th>操作</th><th>耗时</th></tr>
 *   <tr><td>同步（抢票接口内）</td>
 *       <td>限流校验 → 幂等校验 → Redis Lua 预扣 → 写订单 + Outbox</td>
 *       <td>~5ms（全部是内存/单次写入操作）</td></tr>
 *   <tr><td>异步（MQ 消费者）</td>
 *       <td>扣减 DB 库存（行锁竞争）→ 生成票号 → 写票券明细 → 发通知</td>
 *       <td>~30ms（含行锁等待与多次写库）</td></tr>
 * </table>
 * <p>若不异步，抢票接口 RT 会从 5ms 涨到 35ms。
 * 在 3000 QPS 下，这 30ms 的差异意味着需要的并发线程数增加 7 倍，
 * <b>数据库行锁竞争会让整个系统雪崩</b>。</p>
 *
 * <p><b>二、消息体为什么只带 ID 而不带完整对象（重要设计原则）</b></p>
 * <ul>
 *   <li><b>消息体越小，MQ 吞吐越高</b>：完整订单对象可能几 KB，
 *       只带 ID 只有几十字节。</li>
 *   <li><b>避免「消息里的数据已过期」</b>：消息在队列里可能积压几分钟，
 *       期间订单状态可能已变化。只带 ID 让消费者读<b>最新</b>状态。</li>
 *   <li><b>解耦</b>：订单表加字段不需要改消息格式，也就不会出现
 *       「生产者已升级、消费者还是旧版本」的兼容问题。</li>
 * </ul>
 * <p>⚠️ <b>例外</b>：{@code quantity}、{@code ticketTypeId} 这类
 * 「下单瞬间确定、后续不变」的字段可以带上，能省掉消费者的一次查询。</p>
 *
 * <p><b>三、为什么必须带 {@code traceId}</b></p>
 * <ul>
 *   <li>MDC 基于 {@code ThreadLocal}，<b>不会跨线程传递</b>。</li>
 *   <li>生产者把 traceId 放进消息体，消费者取出后重新放入 MDC，
 *       就能把「HTTP 请求日志」与「异步消费日志」串成同一条链路。</li>
 *   <li>排查问题时，「这个订单为什么没出票」的完整链路一目了然。</li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>{@code @NoArgsConstructor} 必须加</b>：Jackson 反序列化需要无参构造器。
 *       ⚠️ 若只加 {@code @AllArgsConstructor}，反序列化会失败 ——
 *       这是「MQ 消息收不到」的常见原因之一。</li>
 *   <li><b>实现 {@code Serializable}</b>：虽然 JSON 转换器不需要，
 *       但保留它可以兼容「切换到 JDK 序列化」的场景，且是消息类的通行约定。</li>
 *   <li>⚠️ <b>不要用 {@code LocalDateTime} 作为消息字段做业务判断</b>：
 *       它没有时区信息，跨时区部署时会出错。
 *       本消息里的 {@code sendTime} 仅用于「消息积压时长」监控，不参与业务逻辑。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@NoArgsConstructor
public class OrderIssueMessage implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 订单 ID（雪花 ID）。
     */
    private Long orderId;

    /**
     * 订单号（便于日志排查，避免只看到一串数字）。
     */
    private String orderNo;

    /**
     * 用户 ID。
     */
    private Long userId;

    /**
     * 场次 ID。
     */
    private Long sessionId;

    /**
     * 票种 ID。
     */
    private Long ticketTypeId;

    /**
     * 数量。
     * <p>带上它可以省掉消费者的一次订单查询（该值下单后不变）。</p>
     */
    private Integer quantity;

    /**
     * 链路追踪 ID。
     * <p>⚠️ 消费者必须把它重新放入 MDC，才能串联「HTTP 请求」与「异步消费」。</p>
     */
    private String traceId;

    /**
     * 消息发送时间（仅用于监控消息积压时长，不参与业务判断）。
     */
    private LocalDateTime sendTime;

    /**
     * 构建消息。
     *
     * @param orderId      订单 ID
     * @param orderNo      订单号
     * @param userId       用户 ID
     * @param sessionId    场次 ID
     * @param ticketTypeId 票种 ID
     * @param quantity     数量
     * @param traceId      链路追踪 ID
     * @return 出票消息
     */
    public static OrderIssueMessage of(Long orderId, String orderNo, Long userId,
                                       Long sessionId, Long ticketTypeId,
                                       Integer quantity, String traceId) {
        OrderIssueMessage message = new OrderIssueMessage();
        message.setOrderId(orderId);
        message.setOrderNo(orderNo);
        message.setUserId(userId);
        message.setSessionId(sessionId);
        message.setTicketTypeId(ticketTypeId);
        message.setQuantity(quantity);
        message.setTraceId(traceId);
        message.setSendTime(LocalDateTime.now());
        return message;
    }
}
