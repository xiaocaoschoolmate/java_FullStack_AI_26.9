package com.smartreserve.common.constant;

/**
 * RabbitMQ 常量定义（交换机 / 队列 / 路由键）
 *
 * <p><b>职责</b>：集中定义所有 MQ 拓扑名称，保证生产者与消费者的声明完全一致。</p>
 *
 * <p><b>一、整体拓扑设计</b></p>
 * <pre>
 *  ┌─────────────────────────────────────────────────────────────────────┐
 *  │  sr.order.exchange （direct，业务主交换机）                           │
 *  │    ├─ routingKey: order.issue   ──▶ sr.order.issue.queue            │
 *  │    │      （异步出票，5 个消费者并发）                                 │
 *  │    └─ routingKey: order.delay   ──▶ sr.order.delay.queue            │
 *  │           （TTL 队列，无消费者，消息到期后死信转发）                    │
 *  └─────────────────────────────────────────────────────────────────────┘
 *                                    │ TTL 到期 → DLX
 *                                    ▼
 *  ┌─────────────────────────────────────────────────────────────────────┐
 *  │  sr.order.dlx （direct，死信交换机）                                 │
 *  │    ├─ routingKey: order.timeout ──▶ sr.order.timeout.queue          │
 *  │    │      （15 分钟超时取消，消费者执行：回补库存 + 触发候补）           │
 *  │    └─ routingKey: order.dead    ──▶ sr.order.dead.queue             │
 *  │           （死信队列，重试耗尽的消息落这里，人工处理）                   │
 *  └─────────────────────────────────────────────────────────────────────┘
 * </pre>
 *
 * <p><b>二、关键设计决策一：为什么用「TTL + DLX」而不是延时插件</b></p>
 * <table border="1">
 *   <tr><th>方案</th><th>优点</th><th>缺点</th><th>本项目选择</th></tr>
 *   <tr><td>rabbitmq_delayed_message_exchange 插件</td>
 *       <td>任意精度延时，语义直观</td>
 *       <td>需在服务端安装插件；Docker 镜像需定制；托管服务可能不提供</td>
 *       <td>❌</td></tr>
 *   <tr><td>TTL + DLX（死信队列）</td>
 *       <td>纯客户端实现，无需插件；原生支持，任何 RabbitMQ 都能跑</td>
 *       <td>⚠️ <b>队列级 TTL 才是可靠的</b>：消息级 TTL 存在「队头阻塞」问题
 *           （先入队的消息未过期，后入队的即使过期也不会被投递）</td>
 *       <td>✅ 本项目用<b>队列级 TTL</b>规避该问题</td></tr>
 *   <tr><td>RocketMQ 原生延时消息</td>
 *       <td>18 个延时级别开箱即用</td>
 *       <td>需额外部署 RocketMQ</td>
 *       <td>❌ 为省一个中间件而选 RabbitMQ</td></tr>
 * </table>
 * <p><b>结论</b>：使用队列级 TTL（整个队列统一 15 分钟），
 * 因为本项目所有订单的支付超时时间都相同，不需要消息级差异化 TTL。</p>
 *
 * <p><b>三、关键设计决策二：为什么必须有死信队列</b></p>
 * <ul>
 *   <li>消息重试 3 次仍失败（如 DB 连接异常、代码 bug），若不落死信队列，
 *       消息会被丢弃 → <b>库存被永久占用，用户投诉</b>。</li>
 *   <li>死信队列 + 运营后台「异常消息」页面 = 人工兜底通道。
 *       这是生产系统与玩具项目的分水岭。</li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>Exchange 类型</b>：{@code direct} 按 routingKey 精确匹配，
 *       性能最好、语义最清晰；{@code topic} 支持通配符适合广播场景；
 *       {@code fanout} 广播给所有绑定队列。本项目用 direct。</li>
 *   <li><b>消息持久化三要素</b>：Exchange 持久化 + Queue 持久化 + 消息 deliveryMode=PERSISTENT，
 *       三者缺一，Broker 重启后消息仍会丢。</li>
 *   <li><b>幂等消费</b>：MQ 只保证「至少一次」投递，消费者必须自己保证幂等
 *       （本项目靠订单状态 CAS + 唯一索引）。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
public final class MqConstants {

    private MqConstants() {
        throw new UnsupportedOperationException("常量类禁止实例化");
    }

    // ==================================================================================
    //  一、交换机（Exchange）
    // ==================================================================================

    /**
     * 预约业务主交换机（direct）
     */
    public static final String EXCHANGE_ORDER = "sr.order.exchange";

    /**
     * 死信交换机（direct）
     * <p>承接两类消息：① TTL 到期的延时消息；② 重试耗尽被拒绝的消息。</p>
     */
    public static final String EXCHANGE_ORDER_DLX = "sr.order.dlx";

    /**
     * AI 知识库交换机（direct）
     * <p>用于文档向量化的异步处理（大文档解析耗时较长，不能阻塞上传接口）。</p>
     */
    public static final String EXCHANGE_AI = "sr.ai.exchange";

    // ==================================================================================
    //  二、队列（Queue）
    // ==================================================================================

    /**
     * 异步出票队列
     * <p><b>作用</b>：抢票接口只做「Redis 预扣 + 订单落库」，把「扣减 DB 库存 + 生成票号」
     * 这类耗时操作异步化，让接口 RT 稳定在毫秒级。</p>
     * <p><b>消费者并发</b>：5~20（见 application.yml 的 listener.simple.concurrency）</p>
     */
    public static final String QUEUE_ORDER_ISSUE = "sr.order.issue.queue";

    /**
     * 延时队列（无消费者，仅做 TTL 中转）
     * <p><b>⚠️ 该队列不能有消费者</b>：一旦有消费者，消息会被立刻取走，
     * 就失去了「等 15 分钟再投递」的作用。</p>
     */
    public static final String QUEUE_ORDER_DELAY = "sr.order.delay.queue";

    /**
     * 超时取消队列
     * <p>消费后执行：订单 10 → 60、回补 Redis/DB 库存、释放限购额度、触发候补递补。</p>
     */
    public static final String QUEUE_ORDER_TIMEOUT = "sr.order.timeout.queue";

    /**
     * 死信队列
     * <p>重试耗尽的消息落这里，由运营后台展示并支持手动重放。</p>
     */
    public static final String QUEUE_ORDER_DEAD = "sr.order.dead.queue";

    /**
     * AI 文档向量化队列
     */
    public static final String QUEUE_AI_DOC_EMBEDDING = "sr.ai.doc.embedding.queue";

    /**
     * AI 向量化失败死信队列
     */
    public static final String QUEUE_AI_DOC_DEAD = "sr.ai.doc.dead.queue";

    // ==================================================================================
    //  三、路由键（Routing Key）
    // ==================================================================================

    /**
     * 异步出票路由键
     */
    public static final String RK_ORDER_ISSUE = "order.issue";

    /**
     * 延时队列路由键（投递到延时队列用）
     */
    public static final String RK_ORDER_DELAY = "order.delay";

    /**
     * 超时取消路由键（延时队列 TTL 到期后，由 DLX 用该键转发）
     */
    public static final String RK_ORDER_TIMEOUT = "order.timeout";

    /**
     * 死信路由键
     */
    public static final String RK_ORDER_DEAD = "order.dead";

    /**
     * AI 文档向量化路由键
     */
    public static final String RK_AI_DOC_EMBEDDING = "ai.doc.embedding";

    /**
     * AI 文档处理失败路由键
     */
    public static final String RK_AI_DOC_DEAD = "ai.doc.dead";

    // ==================================================================================
    //  四、消息头（Header）
    // ==================================================================================

    /**
     * 消息头：链路追踪 ID
     * <p><b>为什么需要</b>：MDC 基于 ThreadLocal，<b>不会跨线程传递</b>。
     * 生产者把 traceId 放进消息头，消费者取出后重新放入 MDC，
     * 就能把「HTTP 请求」与「异步消费」串成同一条链路。</p>
     */
    public static final String HEADER_TRACE_ID = "x-trace-id";

    /**
     * 消息头：重试次数
     */
    public static final String HEADER_RETRY_COUNT = "x-retry-count";

    /**
     * 消息头：首次发送时间（用于计算消息积压时长，排查消费者性能问题）
     */
    public static final String HEADER_FIRST_SEND_TIME = "x-first-send-time";

    // ==================================================================================
    //  五、延时配置
    // ==================================================================================

    /**
     * 订单支付超时延时（毫秒）。
     * <p>⚠️ 与 {@code biz.reservation.pay-timeout-minutes} 必须保持一致，
     * 实际项目中应由配置注入（见 RabbitMQConfig），此处仅作兜底默认值。</p>
     */
    public static final long ORDER_PAY_TIMEOUT_DELAY_MS = 15 * 60 * 1000L;
}
