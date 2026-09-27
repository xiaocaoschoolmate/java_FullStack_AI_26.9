package com.smartreserve.config;

import com.smartreserve.common.constant.MqConstants;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * RabbitMQ 配置
 *
 * <p><b>职责</b>：声明全部交换机、队列、绑定关系，并定制消息转换器与
 * 生产者可靠性回调（confirm / return）。</p>
 *
 * <p><b>一、拓扑结构（与 {@link MqConstants} 中的常量一一对应）</b></p>
 * <pre>
 *  sr.order.exchange (direct) ─┬─ order.issue ──▶ sr.order.issue.queue      【异步出票】
 *                              └─ order.delay ──▶ sr.order.delay.queue      【延时中转，无消费者】
 *                                                       │ TTL 到期 → 死信
 *                                                       ▼
 *  sr.order.dlx (direct) ──────┬─ order.timeout ─▶ sr.order.timeout.queue    【15 分钟超时取消】
 *                              └─ order.dead ────▶ sr.order.dead.queue       【死信，人工兜底】
 * </pre>
 *
 * <p><b>二、关键设计决策一：延时队列为什么用「队列级 TTL + DLX」</b></p>
 * <table border="1">
 *   <tr><th>方案</th><th>可行性</th><th>说明</th></tr>
 *   <tr><td>消息级 TTL（每条消息设不同过期时间）</td><td>❌</td>
 *       <td><b>存在队头阻塞</b>：RabbitMQ 只检查队头消息是否过期。
 *           若先入队的消息 TTL=1 小时，后入队的 TTL=15 分钟，
 *           后者的过期时间到了也不会被投递，必须等前者先出队。
 *           这个坑非常隐蔽，网上大量教程都是错的</td></tr>
 *   <tr><td>队列级 TTL（整个队列统一过期时间）</td><td>✅</td>
 *       <td>消息按序入队、按序过期，不存在队头阻塞。
 *           ⚠️ 前提是<b>所有消息的延时时间相同</b> —— 本项目订单支付超时统一 15 分钟，满足条件</td></tr>
 *   <tr><td>延时插件（delayed_message_exchange）</td><td>✅</td>
 *       <td>支持任意差异化延时，但需服务端装插件。
 *           若将来出现「不同票种不同超时时间」的需求，再迁移到该方案</td></tr>
 * </table>
 *
 * <p><b>三、关键设计决策二：可靠性三件套</b></p>
 * <ol>
 *   <li><b>生产者确认（publisher-confirm）</b>：消息到达 Exchange 后回调。
 *       未收到 ack 说明消息可能丢失，需记录并重发（本项目用 Outbox 本地消息表兜底）。</li>
 *   <li><b>生产者退回（publisher-return）</b>：消息到达 Exchange 但路由不到任何队列时回调。
 *       ⚠️ 必须同时设置 {@code mandatory=true}，否则路由失败的消息会被<b>静默丢弃</b>。</li>
 *   <li><b>消费者手动 ACK</b>：业务处理成功后才 ack。
 *       ⚠️ 自动 ack 在业务抛异常时消息已从队列删除 → 消息丢失，绝不可用于资金/库存场景。</li>
 * </ol>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>Exchange 类型</b>：{@code DirectExchange} 按 routingKey 精确匹配，性能最好；
 *       {@code TopicExchange} 支持通配符；{@code FanoutExchange} 广播。本项目用 Direct。</li>
 *   <li><b>持久化三要素</b>：Exchange durable=true + Queue durable=true +
 *       消息 deliveryMode=PERSISTENT。三者缺一，Broker 重启后消息仍会丢。</li>
 *   <li><b>{@code QueueBuilder}</b>：比 {@code new Queue(...)} 更易读，
 *       且提供了 {@code withArgument} 的链式 API 用于设置 DLX 参数。</li>
 *   <li><b>{@code x-dead-letter-exchange}</b> / <b>{@code x-dead-letter-routing-key}</b>：
 *       队列的「死信路由」参数。消息满足以下任一条件会成为死信：
 *       ① 被消费者 nack 且 requeue=false；② 消息 TTL 过期；③ 队列达到最大长度。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Configuration
public class RabbitMQConfig {

    /**
     * 订单支付超时时间（分钟），从配置读取，用于设置延时队列的 TTL。
     * <p>⚠️ 必须与 {@code biz.reservation.pay-timeout-minutes} 一致，
     * 否则会出现「定时任务兜底扫描的时间」与「延时消息触发的时间」不一致。</p>
     */
    @Value("${biz.reservation.pay-timeout-minutes:15}")
    private int payTimeoutMinutes;

    // ==================================================================================
    //  一、交换机
    // ==================================================================================

    /**
     * 预约业务主交换机。
     *
     * <p>参数说明：{@code name} / {@code durable}（持久化，Broker 重启后仍存在）/
     * {@code autoDelete}（无队列绑定时是否自动删除，⚠️ 必须为 false，
     * 否则应用启动期间队列尚未声明完毕时 Exchange 会被删掉）。</p>
     *
     * @return 主交换机
     */
    @Bean
    public DirectExchange orderExchange() {
        return new DirectExchange(MqConstants.EXCHANGE_ORDER, true, false);
    }

    /**
     * 死信交换机。
     *
     * @return 死信交换机
     */
    @Bean
    public DirectExchange orderDlxExchange() {
        return new DirectExchange(MqConstants.EXCHANGE_ORDER_DLX, true, false);
    }

    /**
     * AI 知识库交换机。
     *
     * <p>用于文档向量化的异步处理 —— 大文档解析耗时较长，不能阻塞上传接口。</p>
     *
     * @return AI 交换机
     */
    @Bean
    public DirectExchange aiExchange() {
        return new DirectExchange(MqConstants.EXCHANGE_AI, true, false);
    }

    // ==================================================================================
    //  二、队列
    // ==================================================================================

    /**
     * 异步出票队列。
     *
     * <p>抢票接口把「扣减 DB 库存 + 生成票号」这类耗时操作投递到这里异步执行，
     * 让接口 RT 稳定在毫秒级。这是「削峰」的核心手段。</p>
     *
     * @return 出票队列
     */
    @Bean
    public Queue orderIssueQueue() {
        return QueueBuilder
                .durable(MqConstants.QUEUE_ORDER_ISSUE)
                .build();
    }

    /**
     * 延时中转队列（<b>无消费者</b>）。
     *
     * <p><b>⚠️ 这个队列绝对不能有消费者</b>：一旦有消费者，消息会被立刻取走，
     * 就失去了「等 15 分钟再投递」的作用。</p>
     *
     * <p>消息进入该队列后，由于设置了 {@code x-message-ttl}，
     * 15 分钟后会自动过期并作为死信被转发到 {@code sr.order.dlx}，
     * 再由 {@code order.timeout} 路由键投递到超时取消队列。</p>
     *
     * @return 延时队列
     */
    @Bean
    public Queue orderDelayQueue() {
        return QueueBuilder
                .durable(MqConstants.QUEUE_ORDER_DELAY)
                // TTL：消息在该队列存活多久后过期（毫秒）
                .ttl(payTimeoutMinutes * 60 * 1000)
                // 过期后转发到哪个交换机
                .deadLetterExchange(MqConstants.EXCHANGE_ORDER_DLX)
                // 转发时使用的路由键（决定最终进哪个队列）
                .deadLetterRoutingKey(MqConstants.RK_ORDER_TIMEOUT)
                .build();
    }

    /**
     * 超时取消队列。
     *
     * <p>消费者执行：订单 10 → 60、回补 Redis/DB 库存、释放限购额度、触发候补递补。
     * 全流程靠订单状态 CAS 保证幂等（延时消息 + 定时兜底任务可能同时触发）。</p>
     *
     * @return 超时取消队列
     */
    @Bean
    public Queue orderTimeoutQueue() {
        return QueueBuilder
                .durable(MqConstants.QUEUE_ORDER_TIMEOUT)
                .build();
    }

    /**
     * 死信队列。
     *
     * <p>重试耗尽的消息落这里，由运营后台展示并支持手动重放。
     * <b>这是生产系统与玩具项目的分水岭</b> —— 没有它，
     * 失败消息会被静默丢弃，库存被永久占用。</p>
     *
     * @return 死信队列
     */
    @Bean
    public Queue orderDeadQueue() {
        return QueueBuilder
                .durable(MqConstants.QUEUE_ORDER_DEAD)
                .build();
    }

    /**
     * AI 文档向量化队列。
     *
     * <p>⚠️ 该队列的消息处理耗时较长（解析 + 向量化可能 30 秒以上），
     * 因此消费者并发数应设得较小（见 application.yml），
     * 避免大量长任务同时占用内存与 Embedding API 配额。</p>
     *
     * @return AI 向量化队列
     */
    @Bean
    public Queue aiDocEmbeddingQueue() {
        return QueueBuilder
                .durable(MqConstants.QUEUE_AI_DOC_EMBEDDING)
                // ⚠️ 队列长度上限：防止上传接口被刷导致消息无限堆积
                .maxLength(10000)
                // 超过上限时拒绝新消息（而不是丢弃队首）—— 保住已入队的文档
                .overflow(QueueBuilder.Overflow.rejectPublish)
                .build();
    }

    /**
     * AI 文档处理死信队列。
     *
     * @return AI 死信队列
     */
    @Bean
    public Queue aiDocDeadQueue() {
        return QueueBuilder
                .durable(MqConstants.QUEUE_AI_DOC_DEAD)
                .build();
    }

    // ==================================================================================
    //  三、绑定关系
    // ==================================================================================

    /**
     * 绑定：出票队列 ← 主交换机（routingKey = order.issue）
     *
     * @return 绑定关系
     */
    @Bean
    public Binding orderIssueBinding() {
        return BindingBuilder
                .bind(orderIssueQueue())
                .to(orderExchange())
                .with(MqConstants.RK_ORDER_ISSUE);
    }

    /**
     * 绑定：延时队列 ← 主交换机（routingKey = order.delay）
     *
     * @return 绑定关系
     */
    @Bean
    public Binding orderDelayBinding() {
        return BindingBuilder
                .bind(orderDelayQueue())
                .to(orderExchange())
                .with(MqConstants.RK_ORDER_DELAY);
    }

    /**
     * 绑定：超时取消队列 ← 死信交换机（routingKey = order.timeout）
     *
     * <p>这是延时队列 TTL 到期后消息的最终去向。</p>
     *
     * @return 绑定关系
     */
    @Bean
    public Binding orderTimeoutBinding() {
        return BindingBuilder
                .bind(orderTimeoutQueue())
                .to(orderDlxExchange())
                .with(MqConstants.RK_ORDER_TIMEOUT);
    }

    /**
     * 绑定：死信队列 ← 死信交换机（routingKey = order.dead）
     *
     * @return 绑定关系
     */
    @Bean
    public Binding orderDeadBinding() {
        return BindingBuilder
                .bind(orderDeadQueue())
                .to(orderDlxExchange())
                .with(MqConstants.RK_ORDER_DEAD);
    }

    /**
     * 绑定：AI 向量化队列 ← AI 交换机。
     *
     * @return 绑定关系
     */
    @Bean
    public Binding aiDocEmbeddingBinding() {
        return BindingBuilder
                .bind(aiDocEmbeddingQueue())
                .to(aiExchange())
                .with(MqConstants.RK_AI_DOC_EMBEDDING);
    }

    /**
     * 绑定：AI 死信队列 ← AI 交换机。
     *
     * @return 绑定关系
     */
    @Bean
    public Binding aiDocDeadBinding() {
        return BindingBuilder
                .bind(aiDocDeadQueue())
                .to(aiExchange())
                .with(MqConstants.RK_AI_DOC_DEAD);
    }

    // ==================================================================================
    //  四、消息转换器
    // ==================================================================================

    /**
     * JSON 消息转换器。
     *
     * <p><b>为什么不使用默认的 {@code SimpleMessageConverter}</b>：
     * 默认转换器使用 Java 原生序列化，要求消息类必须实现 {@code Serializable}，
     * 且产出的消息体是二进制，RabbitMQ 管理台里完全不可读，
     * 排查问题时无法直接看到消息内容。</p>
     *
     * <p>改用 JSON 后：管理台可直接查看消息正文、其他语言的服务也能消费、
     * 消息体积更小。</p>
     *
     * <p>⚠️ <b>安全提示</b>：{@code Jackson2JsonMessageConverter} 默认会从消息头的
     * {@code __TypeId__} 反序列化到任意类，存在安全风险。
     * 生产环境应通过 {@code setClassMapper} 限制可反序列化的类型白名单，
     * 例如只允许 {@code com.smartreserve.mq.message} 包下的类。</p>
     *
     * @return 消息转换器
     */
    @Bean
    public MessageConverter rabbitMessageConverter() {
        return new Jackson2JsonMessageConverter();
    }

    // ==================================================================================
    //  五、生产者可靠性定制
    // ==================================================================================

    /**
     * 定制 RabbitTemplate，挂载 confirm / return 回调。
     *
     * <p><b>两个回调的分工</b>：</p>
     * <ul>
     *   <li><b>ConfirmCallback</b>：消息是否到达 Exchange。
     *       {@code ack=false} 说明 Exchange 不存在或内部错误，需要记录并补偿。</li>
     *   <li><b>ReturnsCallback</b>：消息到达 Exchange 但路由不到任何队列
     *       （routingKey 写错、队列未声明）。⚠️ 必须配合 {@code mandatory=true}，
     *       否则这种消息会被<b>静默丢弃</b>，是「消息莫名其妙消失」的头号原因。</li>
     * </ul>
     *
     * <p><b>为什么本项目还需要 Outbox 本地消息表</b>：
     * 这两个回调是<b>异步</b>的，且应用崩溃时回调可能来不及执行。
     * 要保证「消息一定不丢」，必须用「本地消息表 + 定时补发」的兜底机制 ——
     * 回调只用于「快速发现异常并告警」，不作为唯一的可靠性保障。</p>
     *
     * @param connectionFactory 连接工厂
     * @return 定制后的 RabbitTemplate
     */
    @Bean
    public RabbitTemplate rabbitTemplate(ConnectionFactory connectionFactory) {
        RabbitTemplate template = new RabbitTemplate(connectionFactory);
        template.setMessageConverter(rabbitMessageConverter());
        // ⚠️ 必须为 true，否则路由失败的消息不会触发 ReturnsCallback，而是被直接丢弃
        template.setMandatory(true);

        // ---------- 消息到达 Exchange 的确认回调 ----------
        template.setConfirmCallback((correlationData, ack, cause) -> {
            if (ack) {
                log.debug("[MQ-Confirm] 消息已到达交换机, correlationData={}", correlationData);
            } else {
                // 未到达交换机：需要告警 + 依赖 Outbox 补偿任务重发
                log.error("[MQ-Confirm] 消息未到达交换机！需依赖 Outbox 补偿任务重发, correlationData={}, cause={}",
                        correlationData, cause);
            }
        });

        // ---------- 消息路由失败的退回回调 ----------
        template.setReturnsCallback(returned -> {
            Message message = returned.getMessage();
            log.error("[MQ-Return] 消息路由失败（路由键错误或队列未声明）: exchange={}, routingKey={}, replyCode={}, replyText={}, body={}",
                    returned.getExchange(), returned.getRoutingKey(),
                    returned.getReplyCode(), returned.getReplyText(),
                    new String(message.getBody()));
            // 生产环境应在此写入「异常消息表」，由运营后台展示并支持手动重放
        });

        log.info("[MQ] RabbitTemplate 初始化完成：JSON 转换器 + Confirm/Return 回调已挂载");
        return template;
    }
}
