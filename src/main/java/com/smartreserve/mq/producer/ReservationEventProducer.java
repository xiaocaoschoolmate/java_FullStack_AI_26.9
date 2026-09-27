package com.smartreserve.mq.producer;

import com.smartreserve.common.constant.MqConstants;
import com.smartreserve.mq.message.OrderIssueMessage;
import com.smartreserve.mq.message.OrderTimeoutMessage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;

/**
 * 预约事件生产者
 *
 * <p><b>职责</b>：把预约相关的消息投递到 MQ，是同步链路与异步链路的分界点。</p>
 *
 * <p><b>一、⚠️ 重要设计原则：生产者的消息投递必须与业务写入在同一个事务内</b></p>
 * <p>本类的 {@code sendXxx} 方法<b>不应该</b>被直接调用，而应该通过
 * {@code OutboxMessage}（本地消息表）间接投递：</p>
 * <pre>{@code
 * // ❌ 错误做法（可能丢消息）
 * @Transactional
 * public void submit() {
 *     orderMapper.insert(order);            // ①
 *     producer.sendOrderIssue(msg);         // ② 若此处宕机，订单存在但永不流转
 * }
 *
 * // ✅ 正确做法（本项目）
 * @Transactional
 * public void submit() {
 *     orderMapper.insert(order);                      // ①
 *     outboxMapper.insert(outboxMessage);             // ② 同一个本地事务，要么都成功要么都失败
 * }
 * // ③ 独立的 Outbox 投递线程轮询 outbox 表，调用本类的方法投递
 * }</pre>
 * <p><b>为什么这样更可靠</b>：MQ 发送是「网络操作」，无法与「数据库事务」原子。
 * 把它挪出事务，由「本地事务 + 定时投递」保证最终一致，
 * 就不需要引入 Seata 等分布式事务框架。</p>
 *
 * <p><b>二、为什么消息里要带 traceId</b></p>
 * <ul>
 *   <li>MDC 基于 {@code ThreadLocal}，<b>不会跨线程传递</b>。</li>
 *   <li>这里主动把当前线程的 traceId 塞进消息体，
 *       消费者取出后重新放入 MDC，实现全链路串联。</li>
 *   <li>⚠️ 若在异步线程（如 Outbox 投递线程）中调用，
 *       {@code MDC.get()} 会返回 null —— 此时应使用消息里<b>已保存的</b> traceId。</li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>{@code RabbitTemplate.convertAndSend}</b>：会自动用配置好的
 *       {@code Jackson2JsonMessageConverter} 把对象转成 JSON。</li>
 *   <li><b>重载方法的选择</b>：
 *       {@code convertAndSend(exchange, routingKey, message)} —— 最常用；
 *       加 {@code CorrelationData} 参数可携带业务数据，
 *       在 confirm 回调里用来定位「哪条消息投递失败」。</li>
 *   <li><b>⚠️ 发送失败不代表消息丢了</b>：即使发送时抛异常，
 *       Outbox 表里的记录还在，下一次轮询会重试。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ReservationEventProducer {

    private final RabbitTemplate rabbitTemplate;

    /**
     * 发送「异步出票」消息。
     *
     * <p>调用时机：抢票接口中，Redis 预扣成功且订单落库成功后
     * （由 Outbox 投递线程调用）。</p>
     *
     * @param message 出票消息
     */
    public void sendOrderIssue(OrderIssueMessage message) {
        // 补齐 traceId：若调用方（如 Outbox 线程）未设置，则从当前 MDC 取
        if (message.getTraceId() == null) {
            message.setTraceId(MDC.get(com.smartreserve.common.constant.BizConstants.MDC_TRACE_ID));
        }

        log.info("[MQ发送] 出票消息: orderNo={}, sessionId={}, ticketTypeId={}, quantity={}",
                message.getOrderNo(), message.getSessionId(),
                message.getTicketTypeId(), message.getQuantity());

        rabbitTemplate.convertAndSend(
                MqConstants.EXCHANGE_ORDER,
                MqConstants.RK_ORDER_ISSUE,
                message);
    }

    /**
     * 发送「订单超时」延时消息。
     *
     * <p><b>⚠️ 注意路由键是 {@code order.delay} 而不是 {@code order.timeout}</b>：
     * 消息先进「延时队列」静置 15 分钟，TTL 到期后由死信交换机
     * 用 {@code order.timeout} 路由键转发到「超时取消队列」。</p>
     *
     * <p>调用时机：出票成功后（订单进入「待支付」状态时）。</p>
     *
     * @param message 超时取消消息
     */
    public void sendOrderTimeoutDelay(OrderTimeoutMessage message) {
        if (message.getTraceId() == null) {
            message.setTraceId(MDC.get(com.smartreserve.common.constant.BizConstants.MDC_TRACE_ID));
        }

        log.info("[MQ发送] 延时超时消息（{} 分钟后触发）: orderNo={}",
                "配置的支付超时时间", message.getOrderNo());

        rabbitTemplate.convertAndSend(
                MqConstants.EXCHANGE_ORDER,
                // ⚠️ 这里必须是 order.delay（进延时队列），不是 order.timeout
                MqConstants.RK_ORDER_DELAY,
                message);
    }
}
