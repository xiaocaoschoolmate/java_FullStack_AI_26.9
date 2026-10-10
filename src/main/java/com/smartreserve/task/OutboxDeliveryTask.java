package com.smartreserve.task;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.smartreserve.common.constant.MqConstants;
import com.smartreserve.common.exception.BizException;
import com.smartreserve.common.result.ResultCode;
import com.smartreserve.entity.OutboxMessage;
import com.smartreserve.mapper.OutboxMessageMapper;
import com.smartreserve.mq.message.OrderIssueMessage;
import com.smartreserve.mq.message.OrderTimeoutMessage;
import com.smartreserve.service.ReservationOrderService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Outbox 消息投递任务
 *
 * <p><b>【在业务链路中的位置和作用】</b></p>
 * <pre>
 *   抢票接口（同一个本地事务）
 *     ├─ INSERT t_reservation_order
 *     └─ INSERT t_outbox_message（status=0 待投递）
 *              ↓
 *   【本任务】每 1 秒轮询一次
 *     ├─ MQ 开启 → 投递到 RabbitMQ
 *     └─ MQ 关闭 → 【本地直连】直接调用消费者逻辑（降级模式）
 *              ↓ 投递成功
 *     标记 status=1（CAS，防重复投递）
 *              ↓
 *   MQ 消费者（或本地直连）执行业务
 * </pre>
 *
 * <p><b>【涉及的技术原理】</b></p>
 * <ol>
 *   <li><b>为什么需要 Outbox（回顾）</b>：
 *       「写数据库」和「发消息」无法原子。
 *       把消息先写进<b>同一个本地事务</b>，再由本任务异步投递，
 *       用「至少一次投递 + 消费者幂等」替代分布式事务。</li>
 *
 *   <li><b>⚠️ 本地直连降级模式（本项目特色）</b>：
 *       <pre>
 *   RabbitMQ 未安装时（如本地开发环境），消费者容器会疯狂重连刷爆日志。
 *   但「异步出票」这条链路不能因此断掉 —— 否则整个抢票流程跑不通。

 *   本任务的降级策略：
 *     · order.issue   → 【直接同步调用】handleOrderIssue()，链路完整可用
 *     · order.delay   → 【不投递】，标记为已投递。
 *                       由「订单超时兜底任务」负责超时取消
 *                       （它每 1 分钟扫一次 DB，功能上完全覆盖延时消息）
 *
 *   ⚠️ 降级模式的代价：
 *     · 失去了 MQ 的「削峰」能力 —— 出票变成同步执行，抢票接口 RT 会上升
 *     · 但保留了「业务正确性」，且代码路径与 MQ 模式完全一致
 *     · 生产环境必须开启 MQ（biz.mq.enabled=true）
 *       </pre></li>
 *
 *   <li><b>投递顺序保证</b>：{@code ORDER BY id ASC} 保证同一订单的
 *       「出票消息」先于「延时消息」投递，避免乱序导致的状态错乱。</li>
 *
 *   <li><b>指数退避重试</b>：投递失败时不立即重试，而是把
 *       {@code nextRetryTime} 往后推（1s → 2s → 4s → 8s → 16s），
 *       避免下游整体不可用时形成「重试风暴」。</li>
 * </ol>
 *
 * <p><b>【业务边界处理】</b></p>
 * <table border="1">
 *   <tr><th>边界场景</th><th>处理方式</th></tr>
 *   <tr><td>投递成功但标记失败（进程崩溃）</td>
 *       <td>消息会重复投递 → 由<b>消费者幂等</b>兜底
 *           （订单状态 CAS + {@code uk_ticket_no} 唯一索引）</td></tr>
 *   <tr><td>并发投递同一消息</td>
 *       <td>{@code markSentCas} 的条件是 {@code status = 0}，
 *           只有一个线程能成功 → 避免无意义的重复投递</td></tr>
 *   <tr><td>重试耗尽</td>
 *       <td>status 置为 3（投递失败），由运营后台展示并支持手动重放。
 *           <b>绝不能静默丢弃</b> —— 那会导致订单永久卡住、库存被占用</td></tr>
 *   <tr><td>单批处理量过大</td>
 *       <td>LIMIT 100 分批处理。若积压严重，靠「每 1 秒执行一次」逐步消化，
 *           而不是一次全查出来（会 OOM）</td></tr>
 *   <tr><td>任务执行时间超过调度间隔</td>
 *       <td>⚠️ 用 {@code fixedDelay} 而非 {@code fixedRate}：
 *           fixedDelay 表示「上一次执行<b>结束后</b>再等 N 毫秒」，
 *           保证任务不会并发执行；fixedRate 则会在上次未完成时继续触发，
 *           导致多个实例同时投递同一批消息</td></tr>
 *   <tr><td>多实例部署时重复投递</td>
 *       <td>⚠️ <b>本任务在单机下安全，多实例下会重复投递</b>
 *           （每个实例都扫同一批待投递消息）。
 *           生产环境应：① 加分布式锁；② 或按 bizId 哈希分片，
 *           每个实例只处理自己负责的那部分消息</td></tr>
 * </table>
 *
 * <p><b>【并发扩大 10 倍会先出什么问题】</b></p>
 * <ol>
 *   <li><b>最先出问题：{@code idx_status_next_retry} 的扫描</b>。
 *       每秒扫一次「status=0 且 next_retry_time &lt;= now」。
 *       待投递消息扩大 10 倍后，即使有索引，
 *       每秒扫描的行数也会显著上升，成为 DB 的热点查询。
 *       <b>应对</b>：① 提高扫描间隔到 200ms（更频繁但每次更少）；
 *       ② 已投递消息立即从表中归档删除（保持表小而热）；
 *       ③ 改用「事务提交后立即投递 + 轮询兜底」双通道，
 *       让 99% 的消息走快通道，轮询只处理失败重试的。</li>
 *   <li><b>其次是投递的线程数</b>。本任务是<b>单线程串行投递</b>，
 *       每条消息一次网络往返约 1ms，理论上限 1000 条/秒。
 *       QPS 扩大 10 倍后（假设每单一条消息）会跟不上。
 *       <b>应对</b>：① 改成批量投递（RabbitMQ 不支持批量，但可以并发投递）；
 *       ② 用线程池并发处理，但要注意「同一订单的消息必须串行」。</li>
 *   <li><b>再次是 Outbox 表本身的膨胀</b>。
 *       消息投递后若不清理，表会无限增长，
 *       索引变深、查询变慢、备份变大。
 *       <b>应对</b>：① 已成功投递的消息定期归档（本项目建议保留 7 天）；
 *       ② 用「分区表」按天分区，直接 DROP 老分区（比 DELETE 快得多）。</li>
 * </ol>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OutboxDeliveryTask {

    private final OutboxMessageMapper outboxMessageMapper;
    private final RabbitTemplate rabbitTemplate;
    private final ReservationOrderService reservationOrderService;
    private final ObjectMapper objectMapper;

    /**
     * 是否启用 MQ。
     * <p>关闭时走「本地直连」降级模式。</p>
     */
    @Value("${biz.mq.enabled:true}")
    private boolean mqEnabled;

    /**
     * 单批处理条数。
     * <p>⚠️ 必须限制：故障积压后一次查出百万条会 OOM。</p>
     */
    private static final int BATCH_SIZE = 100;

    /**
     * 最大重试次数。
     */
    private static final int MAX_RETRY = 5;

    /**
     * 投递待发送的 Outbox 消息。
     *
     * <p>⚠️ 用 {@code fixedDelay} 而非 {@code fixedRate}：
     * fixedDelay 保证「上一次执行结束后」再等 1 秒，
     * 任务不会并发执行；fixedRate 则会在上次未完成时继续触发。</p>
     */
    @Scheduled(fixedDelay = 1000L, initialDelay = 5000L)
    public void deliverPendingMessages() {
        List<OutboxMessage> pending;
        try {
            pending = outboxMessageMapper.selectPendingMessages(LocalDateTime.now(), BATCH_SIZE);
        } catch (Exception e) {
            // ⚠️ 查询失败不能让定时任务崩溃 —— Spring 的定时任务若抛出异常，
            //    后续调度会继续（不会停止），但日志会被刷屏。这里主动捕获并降噪
            log.error("[Outbox投递] 查询待投递消息失败", e);
            return;
        }

        if (pending.isEmpty()) {
            return;
        }

        log.debug("[Outbox投递] 本批待投递 {} 条", pending.size());

        for (OutboxMessage message : pending) {
            deliverOne(message);
        }
    }

    // ==================================================================================
    //  私有方法
    // ==================================================================================

    /**
     * 投递单条消息。
     *
     * @param message Outbox 记录
     */
    private void deliverOne(OutboxMessage message) {
        try {
            if (mqEnabled) {
                // ---------- MQ 模式：投递到 RabbitMQ ----------
                // ⚠️ 必须先反序列化成「消息对象」再发，不能直接把 JSON 字符串丢进去。
                //    原因见 deserializePayload 的方法注释（双重编码 bug）。
                Object payload = deserializePayload(message);
                rabbitTemplate.convertAndSend(
                        message.getExchange(),
                        message.getRoutingKey(),
                        payload);
                log.debug("[Outbox投递] 已投递到 MQ: bizType={}, routingKey={}",
                        message.getBizType(), message.getRoutingKey());
            } else {
                // ---------- 本地直连降级模式 ----------
                deliverLocally(message);
            }

            // ---------- 标记已投递（CAS 防重复） ----------
            int rows = outboxMessageMapper.markSentCas(message.getId());
            if (rows == 0) {
                // 已被其他线程投递 → 说明并发投递了，但消费者幂等能兜住
                log.debug("[Outbox投递] 消息已被其他线程投递: id={}", message.getId());
            }

        } catch (Exception e) {
            handleDeliveryFailure(message, e);
        }
    }

    /**
     * <b>本地直连降级投递</b> —— 无 RabbitMQ 时的替代路径。
     *
     * <p><b>⚠️ 处理策略的差异</b>：</p>
     * <table border="1">
     *   <tr><th>消息类型</th><th>本地模式的处理</th><th>理由</th></tr>
     *   <tr><td>{@code ORDER_ISSUE}（出票）</td>
     *       <td><b>直接同步调用</b> {@code handleOrderIssue}</td>
     *       <td>出票是抢票链路的必要环节，不执行会导致订单永远卡在 0 CREATED</td></tr>
     *   <tr><td>{@code ORDER_DELAY}（延时超时）</td>
     *       <td><b>不执行</b>，直接标记为已投递</td>
     *       <td>本地模式没有延时队列。超时取消由
     *           {@code OrderTimeoutFallbackTask}（每分钟扫 DB）负责，
     *           功能上完全覆盖，只是延迟从「精确 15 分钟」变成「15~16 分钟」</td></tr>
     * </table>
     *
     * @param message Outbox 记录
     */
    private void deliverLocally(OutboxMessage message) {
        String bizType = message.getBizType();

        if ("ORDER_ISSUE".equals(bizType)) {
            OrderIssueMessage issueMessage = parsePayload(message.getPayload(), OrderIssueMessage.class);
            reservationOrderService.handleOrderIssue(issueMessage);
            log.info("[Outbox本地直连] 已执行出票: orderNo={}", issueMessage.getOrderNo());

        } else if ("ORDER_DELAY".equals(bizType)) {
            // ⚠️ 本地模式跳过延时消息 —— 由超时兜底任务负责
            log.debug("[Outbox本地直连] 跳过延时消息（由超时兜底任务负责）: bizId={}", message.getBizId());

        } else {
            log.warn("[Outbox本地直连] 未知的消息类型，已忽略: bizType={}", bizType);
        }
    }

    /**
     * 把 Outbox 的 {@code payload}（JSON 字符串）反序列化成对应的消息对象。
     *
     * <p><b>⚠️ 为什么必须反序列化再发（2026-10-10 修复的真实 bug）</b></p>
     * <p>{@code RabbitTemplate} 装配的是 {@code Jackson2JsonMessageConverter}，
     * 它会把传入的对象<b>序列化成 JSON</b> 作为消息体。
     * 而 Outbox 表里存的 {@code payload} 本身<b>已经是 JSON 字符串</b> ——
     * 直接把它传给 {@code convertAndSend}，等于让转换器把「字符串」再序列化一次：</p>
     * <pre>
     *   期望的消息体：{"orderNo":"R2026...","quantity":1}
     *   实际的消息体："{\"orderNo\":\"R2026...\",\"quantity\":1}"   ← 多了一层引号与转义
     * </pre>
     * <p>消费者声明参数为 {@code OrderIssueMessage}，Jackson 拿到的是一个 String，
     * 于是抛：</p>
     * <pre>
     *   MismatchedInputException: Cannot construct instance of `OrderIssueMessage`
     *   (although at least one Creator exists): no String-argument constructor/factory
     *   method to deserialize from String value ('{"orderNo":"R2026..."}')
     * </pre>
     * <p>这是典型的<b>「双重编码」</b>—— 与 Redis 侧 AI 问答缓存踩过的是同一个坑
     * （那里是「手动 writeValueAsString 之后又被序列化器包一层」）。</p>
     *
     * <p><b>注意</b>：本地直连降级路径（{@link #deliverLocally}）本来就先
     * {@code parsePayload(...)} 再调业务，所以一直是对的 ——
     * 只有 MQ 路径漏了这一步，而 MQ 默认关闭时根本跑不到，因此长期未被发现。</p>
     *
     * @param message Outbox 记录
     * @return 反序列化后的消息对象（交给 {@code Jackson2JsonMessageConverter} 重新序列化）
     */
    private Object deserializePayload(OutboxMessage message) {
        String bizType = message.getBizType();
        if ("ORDER_ISSUE".equals(bizType)) {
            return parsePayload(message.getPayload(), OrderIssueMessage.class);
        }
        if ("ORDER_DELAY".equals(bizType)) {
            return parsePayload(message.getPayload(), OrderTimeoutMessage.class);
        }
        // 未知类型不能静默跳过：那会让消息永远停在「待投递」状态，且没有任何告警
        throw new BizException(ResultCode.INTERNAL_SERVER_ERROR,
                "未知的 Outbox 消息类型，无法投递: " + bizType);
    }

    /**
     * 处理投递失败：更新重试计数并安排下次重试。
     *
     * <p><b>指数退避公式</b>：
     * {@code nextRetryTime = now + 1s × 2^retryCount}，
     * 即 1s → 2s → 4s → 8s → 16s。</p>
     *
     * @param message Outbox 记录
     * @param e       失败异常
     */
    private void handleDeliveryFailure(OutboxMessage message, Exception e) {
        int retryCount = message.getRetryCount() == null ? 0 : message.getRetryCount();
        // 指数退避：1s × 2^retryCount，上限 60 秒
        long delaySeconds = Math.min((long) Math.pow(2, retryCount), 60L);
        LocalDateTime nextRetryTime = LocalDateTime.now().plusSeconds(delaySeconds);

        String errorMsg = e.getMessage() == null
                ? e.getClass().getSimpleName() : e.getMessage();
        if (errorMsg.length() > 500) {
            errorMsg = errorMsg.substring(0, 500);
        }

        try {
            outboxMessageMapper.markFailedAndReschedule(
                    message.getId(), nextRetryTime, errorMsg, MAX_RETRY);
        } catch (Exception ex) {
            log.error("[Outbox投递] 更新重试状态失败: id={}", message.getId(), ex);
        }

        if (retryCount + 1 >= MAX_RETRY) {
            // ⚠️ 重试耗尽 → status 置为 3，需要人工介入。
            //    绝不能静默丢弃 —— 否则订单永久卡住、库存被占用
            log.error("[Outbox投递] 重试耗尽，需人工介入！id={}, bizType={}, bizId={}, lastError={}",
                    message.getId(), message.getBizType(), message.getBizId(), errorMsg, e);
        } else {
            log.warn("[Outbox投递] 第 {} 次失败，{} 秒后重试: id={}, bizType={}, error={}",
                    retryCount + 1, delaySeconds, message.getId(), message.getBizType(), errorMsg);
        }
    }

    /**
     * 解析消息体 JSON。
     *
     * <p>⚠️ 解析失败时抛业务异常 → 被 {@link #deliverOne} 捕获 →
     * 走「重试 + 最终进入死信」的路径。
     * <b>不能返回 null</b>：那会导致 {@code handleOrderIssue(null)} 抛 NPE，
     * 异常信息完全看不出根因是「消息体格式错误」。</p>
     *
     * @param payload JSON 字符串
     * @param clazz   目标类型
     * @param <T>     类型参数
     * @return 消息对象
     */
    private <T> T parsePayload(String payload, Class<T> clazz) {
        try {
            return objectMapper.readValue(payload, clazz);
        } catch (Exception e) {
            throw new BizException(ResultCode.INTERNAL_SERVER_ERROR,
                    "Outbox 消息体解析失败: " + e.getMessage(), e);
        }
    }
}
