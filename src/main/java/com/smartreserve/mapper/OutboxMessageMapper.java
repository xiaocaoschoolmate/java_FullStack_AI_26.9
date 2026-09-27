package com.smartreserve.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.smartreserve.entity.OutboxMessage;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 本地消息表 Mapper（Outbox 模式）
 *
 * <p><b>职责</b>：待投递消息的扫描与状态流转，是<b>最终一致性的调度中心</b>。</p>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Mapper
public interface OutboxMessageMapper extends BaseMapper<OutboxMessage> {

    /**
     * <b>扫描待投递消息</b> —— Outbox 投递线程使用（每 1 秒执行）。
     *
     * <p><b>⚠️ 为什么带 {@code next_retry_time <= now}</b>：
     * 这是<b>指数退避重试</b>的实现。失败的消息不会立刻重试
     * （那会在下游服务整体不可用时造成重试风暴），
     * 而是把下次重试时间往后推：
     * {@code nextRetryTime = now + initialInterval × multiplier^retryCount}。</p>
     *
     * <p><b>⚠️ 为什么要 {@code ORDER BY id ASC} 且带 LIMIT</b>：
     * ① 保证消息的投递顺序（对同一订单的操作有先后依赖）；
     * ② 防止故障积压后一次查出百万条导致 OOM。</p>
     *
     * <p><b>⚠️ 索引</b>：{@code idx_status_next_retry(status, next_retry_time)}。</p>
     *
     * @param now   当前时间
     * @param limit 单批条数
     * @return 待投递消息列表
     */
    @Select("""
            SELECT *
            FROM t_outbox_message
            WHERE status = 0
              AND next_retry_time <= #{now}
              AND deleted = 0
            ORDER BY id ASC
            LIMIT #{limit}
            """)
    List<OutboxMessage> selectPendingMessages(@Param("now") LocalDateTime now,
                                              @Param("limit") int limit);

    /**
     * <b>标记消息已投递（CAS）</b>。
     *
     * <p>⚠️ 条件 {@code status = 0} 保证并发投递时只有一次能成功，
     * 避免同一消息被投递到 MQ 两次（虽然消费者幂等能兜住，
     * 但会产生无意义的重复消费）。</p>
     *
     * @param messageId 消息 ID
     * @return 影响行数。0 表示已被其他线程投递
     */
    @Update("""
            UPDATE t_outbox_message
            SET status = 1,
                version = version + 1,
                update_time = NOW()
            WHERE id = #{messageId}
              AND status = 0
              AND deleted = 0
            """)
    int markSentCas(@Param("messageId") Long messageId);

    /**
     * <b>标记投递失败并安排下次重试</b>。
     *
     * @param messageId     消息 ID
     * @param nextRetryTime 下次重试时间（由调用方按指数退避计算）
     * @param lastError     失败原因
     * @return 影响行数
     */
    @Update("""
            UPDATE t_outbox_message
            SET retry_count = retry_count + 1,
                next_retry_time = #{nextRetryTime},
                last_error = #{lastError},
                status = CASE WHEN retry_count + 1 >= #{maxRetry} THEN 3 ELSE 0 END,
                version = version + 1,
                update_time = NOW()
            WHERE id = #{messageId}
              AND deleted = 0
            """)
    int markFailedAndReschedule(@Param("messageId") Long messageId,
                                @Param("nextRetryTime") LocalDateTime nextRetryTime,
                                @Param("lastError") String lastError,
                                @Param("maxRetry") int maxRetry);

    /**
     * 统计待投递消息数量（用于监控告警）。
     *
     * <p><b>为什么要监控这个数字</b>：若待投递数量持续增长，
     * 说明 MQ 或下游服务出问题了。这是「系统健康度」的早期预警信号。</p>
     *
     * @return 待投递消息数
     */
    @Select("""
            SELECT COUNT(*)
            FROM t_outbox_message
            WHERE status = 0
              AND deleted = 0
            """)
    long countPending();
}
