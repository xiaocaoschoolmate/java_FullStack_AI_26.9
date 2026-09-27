package com.smartreserve.mq.consumer;

import com.rabbitmq.client.Channel;
import com.smartreserve.common.constant.BizConstants;
import com.smartreserve.common.constant.MqConstants;
import com.smartreserve.mq.message.OrderIssueMessage;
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
 * 异步出票消费者
 *
 * <p><b>职责</b>：消费出票消息，执行「扣减 DB 库存 + 生成票号 + 发延时消息」，
 * 把抢票接口中的耗时操作挪出同步链路。</p>
 *
 * <p><b>一、手动 ACK 的正确姿势（本类最关键的知识点）</b></p>
 * <pre>{@code
 * // ❌ 自动 ACK（acknowledge-mode=auto）的问题：
 * //    消息一投递给消费者就立刻从队列删除。
 * //    若业务处理到一半抛异常，消息已经没了 → 消息永久丢失 → 库存被占用
 *
 * // ✅ 手动 ACK：
        // 【这里手动 ACK 在干嘛】业务处理成功后，才告诉 RabbitMQ「这条消息我处理完了，可以删了」。
    //   ① 为什么必须手动 ACK（acknowledge-mode=manual）：自动 ACK 是「消息一投出去就删」，
    //      业务抛异常时消息已经没了 → 订单永远不会出票（静默丢数据）；
    //      手动 ACK 保证「处理成功才删」，进程在两者之间崩溃时消息还会被重新投递；
    //   ② 代价：重新投递意味着【消费端必须幂等】—— 出票靠「状态 CAS（0→10）+ 票券 uk_ticket_no 唯一索引」双重保证，
    //      重复消费不会重复出票。
 * //    ① 业务处理成功 → basicAck → 消息从队列删除
        // 【这里 NACK 在干嘛】业务失败时拒绝这条消息，让它进入死信队列（而不是无限重回队列）。
    //   ① 为什么不 requeue=true 无限重试：会造成「失败消息反复投递」的死循环，把消费者线程占满；
    //   ② 本项目配置的是 default-requeue-rejected=false —— 重试耗尽后直接进死信队列，
    //      由人工排查（DLQ 里的消息就是「系统搞不定的订单」，需要人看一眼）。
 * //    ② 业务处理失败 → basicNack(requeue=false) → 消息进入死信队列
 * }</pre>
 * <p><b>⚠️ 为什么是 {@code requeue=false} 而不是 {@code true}</b>：
 * {@code requeue=true} 会把消息重新放回队首，消费者立刻又取到它，
 * 又失败，又放回 —— <b>形成死循环，CPU 打满</b>。
 * 正确做法是 {@code requeue=false}，让消息进死信队列由人工/定时任务处理。</p>
 *
 * <p><b>二、消费幂等（MQ 只保证「至少一次」投递）</b></p>
 * <p>消息可能被重复投递（消费者 ack 丢失、网络抖动）。幂等靠三层保证：</p>
 * <ol>
 *   <li><b>订单状态 CAS</b>：只有 {@code status=0} 的订单才能流转到待支付。</li>
 *   <li><b>{@code uk_ticket_no} 唯一索引</b>：重复出票会因唯一键冲突失败，
 *       捕获该异常并忽略即可。</li>
 *   <li><b>库存扣减的条件更新</b>：{@code WHERE total - sold - locked >= qty}
 *       保证不会扣成负数。</li>
 * </ol>
 *
 * <p><b>三、为什么并发数配置为 5~20（见 application.yml）</b></p>
 * <ul>
 *   <li>出票涉及 DB 行锁竞争（同一票种的库存行）。并发太高会加剧锁等待，
 *       吞吐反而下降。</li>
 *   <li>5~20 是「IO 等待」与「锁竞争」的平衡点，具体值应通过压测确定。</li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
    // 【这个注解在干嘛】声明监听哪个队列/交换机绑定（本项目是 TTL+DLX 的延时队列体系里的出票队列）。
    //   ① 一个队列对应一个消费者类，职责单一；
    //   ② 队列在 RabbitMQConfig 里统一声明（交换机、队列、绑定、DLX 都在那儿），
    //      消费者只负责"消费"，不负责"定义拓扑" —— 这样拓扑变更只改一处。
 *   <li>{@code @RabbitListener}：Spring AMQP 的消费者注解。
 *       方法参数支持自动转换 —— 配置了 {@code Jackson2JsonMessageConverter} 后，
 *       可直接声明为消息类（{@code OrderIssueMessage}）而非 {@code Message}。</li>
 *   <li><b>{@code Channel} 参数</b>：手动 ack 必须注入它。
 *       ⚠️ 不能缓存 Channel 到字段里 —— 它不是线程安全的，且连接恢复后会失效。</li>
 *   <li><b>MDC 恢复</b>：从消息里取 traceId 重新放入 MDC，
 *       让异步消费的日志与发起请求的日志串成一条链路。</li>
 * </ul>
 *
    // 【这个注解在干嘛】通过配置开关控制这个消费者是否注册。
    //   ① 为什么需要：本地没装 RabbitMQ 时，消费者容器会疯狂重连并刷爆日志；
    //      用 biz.mq.enabled=false 就能干净地关掉它（本项目 dev 环境默认关闭）；
    //   ② 关掉之后出票靠谁：OutboxDeliveryTask 在 MQ 关闭时会【直接同步调用】handleOrderIssue，
    //      所以「抢票 → 出票」链路在没有 MQ 的机器上依然能跑通（这是本地开发的降级方案）。
 * <p><b>四、⚠️ 为什么需要 {@code @ConditionalOnProperty} 开关</b></p>
 * <ul>
 *   <li>若 RabbitMQ 未启动，{@code SimpleMessageListenerContainer} 会以<b>极高的频率</b>
 *       反复重连并打印错误日志（每秒数十条），瞬间刷爆日志文件，
 *       同时把真正的业务日志淹没。</li>
 *   <li>加上开关后，本地未装 RabbitMQ 时可通过
 *       {@code biz.mq.enabled=false}（见 application-dev.yml）干净地关闭消费者。</li>
 *   <li>⚠️ <b>这不代表业务可以不用 MQ</b>：预约主链路的异步出票强依赖它。
 *       开关只是让「本地环境不完整」时应用能正常启动、便于前端联调。</li>
 *   <li>{@code matchIfMissing = true} 表示「配置项缺失时默认启用」——
 *       保证生产环境不会因为漏配而静默关闭核心能力。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "biz.mq", name = "enabled", havingValue = "true", matchIfMissing = true)
    // 【这个类在干嘛】监听「出票队列」，收到消息后调用业务方法完成出票（把订单从"已受理"推进到"待支付"并生成票券）。
    //   ① 为什么出票要做成异步：下单接口只做「幂等 + 扣 Redis 库存 + 写订单和 Outbox」，
    //      而出票要扣 DB 库存、生成票券，耗时长；同步做会让接口响应变慢，洪峰下还会占着 Tomcat 线程；
    //   ② 为什么走 MQ 而不是直接开线程：MQ 提供持久化 + 重试 + 削峰，进程崩溃也不丢消息；
    //      而 @Async 的线程池任务在进程崩溃时直接消失。
public class OrderIssueConsumer {

    private final ReservationOrderService reservationOrderService;

    /**
     * 消费出票消息。
     *
     * @param message 出票消息（JSON 自动反序列化）
     * @param channel AMQP 通道（用于手动 ack）
     * @param raw     原始消息（用于读取消息头）
     * @throws IOException ack/nack 失败时抛出
     */
    @RabbitListener(queues = MqConstants.QUEUE_ORDER_ISSUE)
    public void onOrderIssue(OrderIssueMessage message, Channel channel, Message raw) throws IOException {
        // 读取投递标签 —— ack/nack 必须用它
        long deliveryTag = raw.getMessageProperties().getDeliveryTag();
        // 读取消息头里的重试次数（Spring AMQP 在重试时会自动递增）
        Integer retryCount = raw.getMessageProperties().getHeader(MqConstants.HEADER_RETRY_COUNT);

        try {
            // ---------- 1. 恢复 MDC 链路上下文 ----------
            if (message.getTraceId() != null) {
                MDC.put(BizConstants.MDC_TRACE_ID, message.getTraceId());
            }

            log.info("[出票消费] 开始处理: orderNo={}, sessionId={}, ticketTypeId={}, quantity={}, retry={}",
                    message.getOrderNo(), message.getSessionId(),
                    message.getTicketTypeId(), message.getQuantity(), retryCount);

            // ---------- 2. 执行出票业务 ----------
            // ⚠️ 具体的出票逻辑（扣减 DB 库存 → 生成票号 → 写票券明细 → 发延时消息）
            //    在 ReservationOrderService 中实现，见该类的方法注释。
            //    幂等由「订单状态 CAS + uk_ticket_no 唯一索引」保证。
        // 【这行代码在干嘛】把消息转交给 Service 层执行出票业务。
    //   ① 为什么消费者不自己写业务：出票逻辑要能被「MQ 消费者」和「Outbox 本地直连」两条路径复用，
    //      所以必须沉在 Service 层；消费者只做「解消息 → 调业务 → ACK/NACK」这三件事；
    //   ② 出票的业务实现（状态 CAS 0→10、扣 DB 库存、生成票券）在 ReservationOrderServiceImpl.handleOrderIssue。
            reservationOrderService.handleOrderIssue(message);

            // ---------- 3. 业务成功 → 手动 ACK ----------
            // 参数说明：deliveryTag（投递标签）、multiple（false = 只确认当前这一条）
            channel.basicAck(deliveryTag, false);
            log.info("[出票消费] 处理成功: orderNo={}", message.getOrderNo());

        } catch (Exception e) {
            // ---------- 4. 业务失败 → NACK 且不重回队列（进死信队列） ----------
            log.error("[出票消费] 处理失败，消息将进入死信队列: orderNo={}", message.getOrderNo(), e);

            // ⚠️ requeue=false：绝不能设为 true，否则会形成「失败→重入队→再失败」的死循环，
            //    消费者 CPU 会被瞬间打满，整个 MQ 集群受影响。
            channel.basicNack(deliveryTag, false, false);
        } finally {
            // ⚠️ 必须清理：消费者线程是池化复用的，不清理会污染下一条消息的日志
            MDC.clear();
        }
    }
}
