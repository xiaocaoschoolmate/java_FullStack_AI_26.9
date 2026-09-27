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
 * <p><b>职责</b>：把「业务数据变更」与「消息发送」绑定在同一个本地事务中，
 * 由独立线程可靠投递，实现「至少一次投递 + 消费者幂等 = 最终一致」。</p>
 *
 * <p><b>核心设计决策：为什么需要本地消息表（Outbox 模式）</b></p>
 * <p>问题场景：抢票成功后需要「写订单」+「发 MQ 出票消息」两个动作。</p>
 * <pre>
 *   ❌ 方案一：先写库，再发 MQ
 *      orderMapper.insert(order);      // ① 成功
 *      rabbitTemplate.send(msg);       // ② 服务宕机 → 消息永远发不出去
 *      → 订单存在但永不流转（库存被永久占用）

 *   ❌ 方案二：先发 MQ，再写库
 *      rabbitTemplate.send(msg);       // ① 成功
 *      orderMapper.insert(order);      // ② 写库失败 → 消费者拿到消息却没有订单
 *      → 消费者报错，消息进死信

 *   ❌ 方案三：用分布式事务（Seata AT/TCC）
 *      → 性能损耗大、组件复杂，对「秒级最终一致可接受」的预约场景属于过度设计

 *   ✅ 方案四：本地消息表（本项目采用）
 *      @Transactional {
 *          orderMapper.insert(order);              // ① 业务写入
 *          outboxMapper.insert(outboxMessage);     // ② 消息写入（同一个本地事务！）
 *      }
 *      // ③ 独立线程轮询 outbox 表，把消息投递到 MQ，成功后标记 status=1
 *      // ④ 若投递失败，由重试机制继续投递（next_retry_time 控制退避）
 * </pre>
 * <p><b>为什么这样能保证不丢消息</b>：①和②在同一个本地事务里，
 * 要么都成功要么都失败，不存在「订单写了但消息没写」的情况。
 * 而「消息写成功了但投递失败」则由轮询线程兜底重试。
 * <b>这是不引入分布式事务框架就能解决一致性问题的标准做法。</b></p>
 *
 * <p><b>投递的三种实现方式（本项目推荐第一种）</b></p>
 * <ol>
 *   <li><b>定时轮询</b>（最简单可靠）：每 1 秒扫一次 {@code status=0 且 next_retry_time <= now}，
 *       投递成功则更新状态。延迟最大 1 秒，对预约场景完全够用。</li>
 *   <li><b>事务提交后触发</b>：用 {@code TransactionSynchronizationManager}
 *       注册 {@code afterCommit} 回调，立即投递（延迟更低，但仍需轮询兜底）。</li>
 *   <li><b>CDC（Debezium 监听 binlog）</b>：最优雅但需要额外组件，学习项目不必。</li>
 * </ol>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>「至少一次」而非「恰好一次」</b>：MQ 只能保证至少一次投递，
 *       「恰好一次」必须由消费者侧的<b>幂等</b>来实现。
 *       本项目消费者靠订单状态 CAS + {@code uk_ticket_no} 唯一索引保证幂等。</li>
 *   <li><b>指数退避重试</b>：{@code nextRetryTime = now + initialInterval * multiplier^retryCount}。
 *       避免「失败后立刻重试」造成的重试风暴（尤其在下游服务整体不可用时）。</li>
 *   <li>⚠️ <b>Outbox 表必须有清理策略</b>：已成功投递的消息应定期归档删除，
 *       否则这张表会无限膨胀，拖慢轮询查询。</li>
 * </ul>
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
