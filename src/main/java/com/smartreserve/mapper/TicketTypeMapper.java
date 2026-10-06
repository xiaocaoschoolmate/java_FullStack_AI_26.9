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
     * <p><b>⚠️ 关于 {@code locked_stock}（现状说明）</b>：
     * 该字段的语义是「Redis 已预扣但 DB 尚未确认出票」的数量，
     * 原本为「预扣 → 出票」<b>两阶段流程</b>设计。
     * <b>本项目实际采用单阶段</b>：抢票只做 Redis 预扣，出票时直接调用本方法扣减，
     * 因此 {@code locked_stock} 恒为 0，WHERE 里的该项<b>当前恒真</b>。
     * 保留它有两个理由：① 兼容可能存在的历史数据；
     * ② 将来若要恢复两阶段流程，无需修改 SQL。
     * 「预扣堆积」的检测已改由 {@code StockReconcileTask} 基于订单状态完成。</p>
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
}
