package com.smartreserve.mq.consumer;

import com.rabbitmq.client.Channel;
import com.smartreserve.common.constant.BizConstants;
import com.smartreserve.common.constant.MqConstants;
import com.smartreserve.mq.message.OrderTimeoutMessage;
import com.smartreserve.service.ReservationOrderService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.IOException;

/**
 * 订单超时取消消费者
 *
 * <p><b>职责</b>：消费延时队列 TTL 到期后转发的消息，
 * 执行「关闭订单 + 回补库存 + 释放限购额度 + 触发候补递补」。</p>
 *
 * <p><b>一、完整的延时链路回顾</b></p>
 * <pre>
 *   出票成功 → 发消息到 order.delay 路由键
 *     ↓
 *   sr.order.delay.queue  【无消费者，消息静置 15 分钟】
 *     ↓ TTL 到期 → 死信转发
 *   sr.order.dlx (order.timeout)
 *     ↓
 *   sr.order.timeout.queue
 *     ↓
 *   本消费者 ← 你在这里
 * </pre>
 *
 * <p><b>二、⚠️ 双保险：为什么还需要定时任务兜底</b></p>
 * <table border="1">
 *   <tr><th>触发方式</th><th>优点</th><th>风险</th></tr>
 *   <tr><td>延时消息（本消费者）</td>
 *       <td>精准、实时、不消耗 DB 资源</td>
 *       <td>⚠️ 消息可能丢（Broker 重启、队列误删、死信转发异常）</td></tr>
 *   <tr><td>定时扫描兜底</td>
 *       <td>只要 DB 还在，超时订单<b>一定会被处理</b></td>
 *       <td>有延迟（最多 1 分钟）、需要扫表</td></tr>
 * </table>
 * <p><b>两者同时触发不会重复处理</b>：最终都走订单状态 CAS
 * （{@code UPDATE ... WHERE status = 10}），只有一个能成功。
 * 这正是「CAS 天然幂等」的价值所在。</p>
 *
 * <p><b>三、四个动作必须保持一致的顺序</b></p>
 * <ol>
 *   <li><b>订单状态 CAS</b>（10 → 60）：<b>必须第一步</b>，它是幂等的闸门。
 *       影响行数为 0 说明已被处理，直接返回，不执行后续动作。</li>
 *   <li><b>回补 Redis 库存</b>：Lua 脚本，带上限保护防重复回补。</li>
 *   <li><b>回补 DB 库存</b>：条件更新 {@code WHERE sold_stock >= qty} 防负数。</li>
 *   <li><b>释放限购额度</b>：条件更新 {@code WHERE used_count >= qty} 防负数。</li>
 * </ol>
 * <p>2/3/4 步都依赖第 1 步的 CAS 结果，所以必须在同一个方法内顺序执行，
 * 且 1/3/4 应在同一个数据库事务中（Redis 操作无法进事务，用补偿兜底）。</p>
 *
 * <p><b>四、为什么要触发候补递补</b></p>
 * <ul>
 *   <li>库存回补后，如果有候补用户在排队，这个名额应该立刻给他们，
 *       而不是留在池子里等下一次抢票。</li>
 *   <li>递补动作必须加分布式锁（{@code lock:waitlist:{sid}:{ttid}}）：
 *       库存回补可能由「用户取消」「超时关闭」「退款」三处并发触发，
 *       不加锁会导致同一库存被递补给多个候补用户 → 超卖。</li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
    // 【这个注解在干嘛】声明监听超时队列 —— 该队列的 TTL 与死信绑定在 RabbitMQConfig 中统一声明。
    //   ① 队列级 TTL 的关键收益：规避「消息级 TTL 的队头阻塞」问题
    //      （若每条消息各设 TTL，RabbitMQ 只检查队头那条，后面早过期的消息要等队头到期才被处理）；
    //   ② 消费者只负责消费，拓扑定义集中在配置类。
 *   <li>{@code @RabbitListener} 的自动类型转换：声明为 {@code OrderTimeoutMessage}
 *       即可，无需手动解析 JSON。</li>
 *   <li><b>手动 ack 与 MDC</b>：与 {@code OrderIssueConsumer} 同理，
 *       见该类的详细注释。</li>
 * </ul>
 *
    // 【这个注解在干嘛】通过业务配置开关控制消费者是否注册（本地没装 RabbitMQ 时关掉，避免疯狂重连刷日志）。
    //   ① 关掉后超时取消靠谁：OrderTimeoutFallbackTask 每 60 秒扫一次兜底，所以功能不缺失，只是取消延迟变大；
    //   ② 这与 OrderIssueConsumer 是同一套开关策略：所有 MQ 消费者统一受 biz.mq.enabled 控制。
 * <p><b>五、⚠️ 关于 {@code @ConditionalOnProperty} 开关</b></p>
 * <p>与 {@code OrderIssueConsumer} 同理：RabbitMQ 未启动时，
 * 消费者容器会疯狂重连并刷爆日志。通过 {@code biz.mq.enabled=false}
 * 可临时关闭。详见该类注释。</p>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "biz.mq", name = "enabled", havingValue = "true", matchIfMissing = true)
    // 【这个类在干嘛】监听「订单超时队列」，收到延时消息后执行超时取消 —— 超时取消双保险的第一道。
    //   ① 为什么用延时消息：订单创建时就投一条 TTL=15 分钟的延时消息（队列级 TTL + DLX），
    //      到点自动进入本队列，触发取消 —— 相比「定时任务每分钟扫全表」，它精确且不扫无用数据；
    //   ② 为什么还要有第二道（OrderTimeoutFallbackTask）：MQ 可能丢消息，丢了就意味着那个用户的名额
    //      被永久占用（库存泄漏），所以必须有定时扫描兜底。
public class OrderTimeoutConsumer {

    private final ReservationOrderService reservationOrderService;

    /**
     * 消费超时取消消息。
     *
     * @param message 超时消息
     * @param channel AMQP 通道
     * @param raw     原始消息
     * @throws IOException ack/nack 失败时抛出
     */
    @RabbitListener(queues = MqConstants.QUEUE_ORDER_TIMEOUT)
    public void onOrderTimeout(OrderTimeoutMessage message, Channel channel, Message raw) throws IOException {
        long deliveryTag = raw.getMessageProperties().getDeliveryTag();

        try {
            if (message.getTraceId() != null) {
                MDC.put(BizConstants.MDC_TRACE_ID, message.getTraceId());
            }

            log.info("[超时取消消费] 开始处理: orderNo={}, source={}",
                    message.getOrderNo(), message.getSource());

            // ⚠️ 具体逻辑（状态 CAS → 回补库存 → 释放额度 → 触发候补）
            //    在 ReservationOrderService 中实现，见该类的方法注释。
        // 【这行代码在干嘛】把消息转交给 Service 执行超时取消业务流程。
    //   ① 业务内容：状态 CAS（10 待支付 → 60 超时关闭）→ 回补库存（带回补上限保护）→ 递补候补队列；
    //   ② ⚠️ 幂等关键：CAS 的影响行数为 0 就说明「已经被处理过」（比如兜底任务先跑完了），
    //      此时必须直接返回，绝不能再回补一次库存 —— 重复回补会产生幽灵库存，最终导致超卖。
            reservationOrderService.handleOrderTimeout(message);

        // 【这里手动 ACK 在干嘛】业务成功后才确认消息，保证「消息不丢」。
    //   ① 与出票消费者同理：自动 ACK 会在业务抛异常时丢消息 → 订单永远不会关闭 → 库存泄漏；
    //   ② 手动 ACK 的代价是「可能重复投递」，所以业务必须幂等（靠上面的状态 CAS 保证）。
            channel.basicAck(deliveryTag, false);
            log.info("[超时取消消费] 处理成功: orderNo={}", message.getOrderNo());

        } catch (Exception e) {
            log.error("[超时取消消费] 处理失败，消息将进入死信队列: orderNo={}",
                    message.getOrderNo(), e);
            // ⚠️ requeue=false：避免失败消息重回队列造成死循环
        // 【这里 NACK 在干嘛】处理失败时拒绝消息，让它进死信队列而不是无限重回队列。
    //   ① 无限 requeue 会让失败消息反复投递、占满消费者线程；
    //   ② 进入 DLQ 的消息是「系统没能自动修好的订单」，需要人工看一眼 ——
    //      同时这些订单还有最后一道兜底：定时扫描任务会在下一轮继续尝试取消。
            channel.basicNack(deliveryTag, false, false);
        } finally {
            MDC.clear();
        }
    }
}
