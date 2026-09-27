package com.smartreserve.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.smartreserve.entity.Waitlist;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * 候补记录 Mapper
 *
 * <p><b>职责</b>：候补队列的持久化操作，含<b>递补状态 CAS</b>。</p>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Mapper
public interface WaitlistMapper extends BaseMapper<Waitlist> {

    /**
     * <b>取候补队首（DB 侧）</b> —— Redis 不可用时的降级路径。
     *
     * <p>⚠️ 正常情况下递补走 Redis {@code ZPOPMIN}（O(logN)，快几个数量级）。
     * 本方法是<b>兜底</b>：当 Redis 不可用或 ZSet 丢失时，
     * 从 DB 按 {@code seq} 重新取队首。</p>
     *
     * <p><b>⚠️ 索引</b>：{@code idx_session_tt_status_seq(session_id, ticket_type_id, status, seq)}
     * —— 四列覆盖，可完全避免回表，直接按索引顺序取出队首。</p>
     *
     * @param sessionId    场次 ID
     * @param ticketTypeId 票种 ID
     * @return 队首候补记录，队列为空时返回 null
     */
    @Select("""
            SELECT *
            FROM t_waitlist
            WHERE session_id = #{sessionId}
              AND ticket_type_id = #{ticketTypeId}
              AND status = 1
              AND deleted = 0
            ORDER BY seq ASC
            LIMIT 1
            """)
    Waitlist selectQueueHead(@Param("sessionId") Long sessionId,
                             @Param("ticketTypeId") Long ticketTypeId);

    /**
     * <b>递补 CAS 更新</b> —— 把候补记录从「排队中」置为「已递补待支付」。
     *
     * <p>⚠️ 条件 {@code status = 1} 保证同一候补用户不会被重复递补。
     * 即使「Redis ZPOPMIN」与「定时兜底任务」同时触发，
     * 也只有一个能成功更新，另一个影响行数为 0 → 直接放弃。</p>
     *
     * @param waitlistId  候补记录 ID
     * @param expireTime  递补后的支付截止时间
     * @return 影响行数。0 表示已被其他线程递补
     */
    @Update("""
            UPDATE t_waitlist
            SET status = 2,
                notify_time = NOW(),
                expire_time = #{expireTime},
                version = version + 1,
                update_time = NOW()
            WHERE id = #{waitlistId}
              AND status = 1
              AND deleted = 0
            """)
    int promoteCas(@Param("waitlistId") Long waitlistId,
                   @Param("expireTime") java.time.LocalDateTime expireTime);

    /**
     * <b>递补超时过期 CAS</b> —— 把「已递补待支付」且已超时的记录置为「已过期」。
     *
     * <p>处理完后需要继续顺延给下一位候补用户。</p>
     *
     * @param waitlistId 候补记录 ID
     * @return 影响行数。0 表示状态已变化（用户已支付或已放弃）
     */
    @Update("""
            UPDATE t_waitlist
            SET status = 4,
                version = version + 1,
                update_time = NOW()
            WHERE id = #{waitlistId}
              AND status = 2
              AND expire_time < NOW()
              AND deleted = 0
            """)
    int expirePromotionCas(@Param("waitlistId") Long waitlistId);

    /**
     * 查询「已递补但超时未支付」的记录（定时兜底任务使用）。
     *
     * @param limit 单批条数
     * @return 超时候补记录列表
     */
    @Select("""
            SELECT *
            FROM t_waitlist
            WHERE status = 2
              AND expire_time < NOW()
              AND deleted = 0
            ORDER BY expire_time ASC
            LIMIT #{limit}
            """)
    List<Waitlist> selectExpiredPromotions(@Param("limit") int limit);

    /**
     * 查询用户在指定场次的候补记录（防重复候补）。
     *
     * @param sessionId    场次 ID
     * @param ticketTypeId 票种 ID
     * @param userId       用户 ID
     * @return 候补记录，不存在时返回 null
     */
    @Select("""
            SELECT *
            FROM t_waitlist
            WHERE session_id = #{sessionId}
              AND ticket_type_id = #{ticketTypeId}
              AND user_id = #{userId}
              AND deleted = 0
            """)
    Waitlist selectByUserAndSession(@Param("sessionId") Long sessionId,
                                    @Param("ticketTypeId") Long ticketTypeId,
                                    @Param("userId") Long userId);
}
