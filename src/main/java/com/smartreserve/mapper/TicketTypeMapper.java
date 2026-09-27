package com.smartreserve.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.smartreserve.entity.TicketType;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * 票种 Mapper
 *
 * <p><b>职责</b>：票种的持久化操作，含本项目<b>防超卖的核心 SQL</b>。</p>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li>⚠️ <b>{@code @Update} 的返回值是「影响行数」</b>，
 *       这是判断操作是否成功的<b>唯一正确方式</b>。
 *       很多初学者用「先查询再判断」来确认结果，那既慢又有并发问题。</li>
 *   <li><b>为什么 SQL 里带 {@code deleted = 0}</b>：
 *       {@code @TableLogic} 的自动追加<b>只对 MyBatis-Plus 自动生成的方法生效</b>
 *       （如 {@code updateById}）。手写 {@code @Update}/{@code @Select}
 *       必须自己加逻辑删除条件，否则会操作到已删除数据。
 *       <b>这是最容易忽略的坑之一。</b></li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Mapper
public interface TicketTypeMapper extends BaseMapper<TicketType> {

    /**
     * <b>库存原子扣减</b> —— 防超卖的核心 SQL。
     *
     * <p><b>⚠️ 这是本项目最重要的 SQL，必须理解每一处设计</b>：</p>
     * <pre>{@code
     * UPDATE t_ticket_type
     * SET sold_stock = sold_stock + #{qty},
     *     version = version + 1,
     *     update_time = NOW()
     * WHERE id = #{id}
     *   AND total_stock - sold_stock - locked_stock >= #{qty}   ← 关键！
     *   AND deleted = 0
     * }</pre>
     *
     * <p><b>为什么把校验条件写进 WHERE 而不是先 SELECT</b>：</p>
     * <pre>
     *   ❌ 先查后改（必然超卖）：
     *      线程A: SELECT ... → 可用 1
     *      线程B: SELECT ... → 可用 1     ← 两个线程都读到 1
     *      线程A: UPDATE sold_stock = sold_stock + 1
     *      线程B: UPDATE sold_stock = sold_stock + 1   ← 卖了 2 张，但只有 1 张
     *
     *   ✅ 条件更新（不会超卖）：
     *      InnoDB 对 UPDATE 加行锁，两个 UPDATE 串行执行。
     *      线程B 执行时 sold_stock 已 +1，WHERE 条件不满足 → 影响行数 0 → 业务拒绝
     * </pre>
     *
     * <p><b>为什么还要减 {@code locked_stock}</b>：
     * {@code locked_stock} 表示「Redis 已预扣但 DB 尚未确认出票」的数量。
     * 若不计入，会出现「Redis 已扣光但 DB 还有库存」的窗口期，
     * 导致 DB 侧超卖。</p>
     *
     * <p>⚠️ <b>该方法的调用时机</b>：在 MQ 消费者（异步出票）中调用，
     * <b>不在抢票接口的同步链路里</b>。抢票接口只做 Redis 预扣，
     * 这是「让接口 RT 稳定在毫秒级」的关键。</p>
     *
     * @param ticketTypeId 票种 ID
     * @param qty          扣减数量
     * @return 影响行数。0 表示库存不足（或票种已删除），业务应拒绝
     */
    @Update("""
            UPDATE t_ticket_type
            SET sold_stock = sold_stock + #{qty},
                version = version + 1,
                update_time = NOW()
            WHERE id = #{ticketTypeId}
              AND total_stock - sold_stock - locked_stock >= #{qty}
              AND deleted = 0
            """)
    int deductStock(@Param("ticketTypeId") Long ticketTypeId,
                    @Param("qty") int qty);

    /**
     * <b>库存回补</b> —— 订单取消/超时/退款时调用。
     *
     * <p><b>⚠️ 为什么必须有 {@code sold_stock >= #{qty}} 这个下界保护</b>：
     * 库存回补可能被多处触发（用户取消、超时关闭、退款成功、人工修正）。
     * 若某个环节重复触发，库存会被反复加回去，最终出现
     * 「剩余票数 100，但实际只卖出 10 张」的<b>幽灵库存</b> ——
     * 这同样是灾难（后续会超卖）。</p>
     * <p>下界保护保证：<b>回补的量永远不会超过已扣减的量</b>。</p>
     *
     * <p>⚠️ 该方法的调用必须与「订单状态 CAS 更新」在同一事务内，
     * 且只有在 CAS 影响行数为 1 时才执行 —— 否则就是重复回补。</p>
     *
     * @param ticketTypeId 票种 ID
     * @param qty          回补数量
     * @return 影响行数。0 表示无需回补（已回补过）或数据异常
     */
    @Update("""
            UPDATE t_ticket_type
            SET sold_stock = sold_stock - #{qty},
                version = version + 1,
                update_time = NOW()
            WHERE id = #{ticketTypeId}
              AND sold_stock >= #{qty}
              AND deleted = 0
            """)
    int rollbackStock(@Param("ticketTypeId") Long ticketTypeId,
                      @Param("qty") int qty);

    /**
     * <b>预扣中库存 +N</b> —— 抢票接口 Redis 预扣成功后调用。
     *
     * <p>用于让 DB 侧的 {@code locked_stock} 反映「Redis 已预扣但尚未出票」的数量，
     * 使得「DB 可用库存」与「Redis 可用库存」在正常流程下保持同步。</p>
     *
     * @param ticketTypeId 票种 ID
     * @param qty          预扣数量
     * @return 影响行数
     */
    @Update("""
            UPDATE t_ticket_type
            SET locked_stock = locked_stock + #{qty},
                version = version + 1,
                update_time = NOW()
            WHERE id = #{ticketTypeId}
              AND deleted = 0
            """)
    int increaseLockedStock(@Param("ticketTypeId") Long ticketTypeId,
                            @Param("qty") int qty);

    /**
     * <b>预扣转已售</b> —— 异步出票成功后调用。
     *
     * <p>把 {@code locked_stock} 转为 {@code sold_stock}：
     * 预扣中的数量「落地」为真正卖出的数量。</p>
     *
     * <p>⚠️ 这个转换必须与 {@link #deductStock} 二选一：
     * 本项目采用「先 {@code increaseLockedStock}，出票时把 locked 转 sold」的两阶段方式，
     * 这样 DB 侧的库存变化与 Redis 侧完全对应，便于对账。</p>
     *
     * @param ticketTypeId 票种 ID
     * @param qty          数量
     * @return 影响行数
     */
    @Update("""
            UPDATE t_ticket_type
            SET locked_stock = locked_stock - #{qty},
                sold_stock = sold_stock + #{qty},
                version = version + 1,
                update_time = NOW()
            WHERE id = #{ticketTypeId}
              AND locked_stock >= #{qty}
              AND deleted = 0
            """)
    int confirmLockedToSold(@Param("ticketTypeId") Long ticketTypeId,
                            @Param("qty") int qty);

    /**
     * 查询某场次下所有上架票种（场次详情页用）。
     *
     * @param sessionId 场次 ID
     * @return 票种列表
     */
    @Select("""
            SELECT *
            FROM t_ticket_type
            WHERE session_id = #{sessionId}
              AND status = 1
              AND deleted = 0
            ORDER BY price_cent ASC
            """)
    List<TicketType> selectOnSaleBySessionId(@Param("sessionId") Long sessionId);

    /**
     * <b>库存对账查询</b>：找出「预扣中库存不为 0 且长时间未归零」的票种。
     *
     * <p>这些票种说明有出票任务失败堆积（MQ 消息丢失或消费失败），
     * 需要人工介入。对账任务每天跑一次并告警。</p>
     *
     * @return 异常票种列表
     */
    @Select("""
            SELECT *
            FROM t_ticket_type
            WHERE locked_stock > 0
              AND update_time < DATE_SUB(NOW(), INTERVAL 30 MINUTE)
              AND deleted = 0
            """)
    List<TicketType> selectStaleLockedStock();
}
