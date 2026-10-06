package com.smartreserve.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.smartreserve.entity.ReservationOrder;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 预约单 Mapper
 *
 * <p><b>职责</b>：预约单的持久化操作。除 MyBatis-Plus 提供的通用 CRUD 外，
 * 本接口定义了本项目<b>最核心的两条 SQL</b>：状态机 CAS 更新与超时订单扫描。</p>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>{@code BaseMapper<T>}</b>：MyBatis-Plus 提供的通用 Mapper，
 *       内含 {@code insert} / {@code selectById} / {@code updateById} /
 *       {@code selectPage} 等 17 个常用方法，无需写 XML。
 *       ⚠️ 它<b>只有单表 CRUD</b>，多表 join 仍需手写 XML 或 {@code @Select}。</li>
 *   <li><b>为什么不需要 {@code @Mapper} 注解</b>：启动类上的
 *       {@code @MapperScan("com.smartreserve.mapper")} 已经批量注册了。
 *       这里保留 {@code @Mapper} 是为了「单文件自解释」——
 *       即便有人单独看这个文件，也能立刻知道它是 Mapper。</li>
 *   <li><b>{@code @Param} 的作用</b>：MyBatis 在<b>多参数</b>方法中
 *       必须用 {@code @Param} 指定参数名，否则只能用 {@code arg0}/{@code param1} 引用，
 *       极易出错。⚠️ 单参数时如果参数是对象，MyBatis 会直接展开其属性，
 *       不需要 {@code @Param}。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Mapper
public interface ReservationOrderMapper extends BaseMapper<ReservationOrder> {

    /**
     * <b>状态机 CAS 更新</b> —— 本项目并发控制的核心手段。
     *
     * <p><b>为什么必须用 CAS 而不是先查后改</b>：</p>
     * <pre>
     *   ❌ 错误做法（存在并发窗口）：
     *      Order order = mapper.selectById(id);
     *      if (order.getStatus() == PENDING_PAY) {     // 线程 A、B 都通过判断
     *          order.setStatus(CANCELLED);
     *          mapper.updateById(order);                // 两个线程都执行了取消逻辑
     *      }
     *      → 库存被回补两次！→ 幽灵库存（剩余票数虚高）
     *
     *   ✅ 正确做法（CAS）：
     *      int rows = mapper.updateStatusCas(id, PENDING_PAY, CANCELLED);
     *      if (rows == 0) {
     *          // 已被其他线程处理，直接返回，不重复执行副作用
     *      }
     * </pre>
     *
     * <p><b>⚠️ 为什么用 status 而不是 version 做 CAS 条件</b>：
     * 「状态」本身就是最精确的并发控制条件，语义比版本号清晰得多。
     * {@code WHERE status = 10} 一眼就能看出「只有待支付状态才能被取消」；
     * 而 {@code WHERE version = 3} 需要回溯上下文才知道意图。</p>
     *
     * @param orderId    订单 ID
     * @param fromStatus 期望的当前状态（CAS 条件）
     * @param toStatus   目标状态
     * @return 影响行数。0 表示并发冲突或状态不匹配，调用方应直接返回不做后续副作用
     */
    @Update("""
            UPDATE t_reservation_order
            SET status = #{toStatus},
                version = version + 1,
                update_time = NOW()
            WHERE id = #{orderId}
              AND status = #{fromStatus}
              AND deleted = 0
            """)
    int updateStatusCas(@Param("orderId") Long orderId,
                        @Param("fromStatus") Integer fromStatus,
                        @Param("toStatus") Integer toStatus);

    /**
     * <b>带取消信息的 CAS 更新</b> —— 取消/关闭订单时使用。
     *
     * @param orderId      订单 ID
     * @param fromStatus   期望的当前状态
     * @param toStatus     目标状态
     * @param cancelReason 取消原因码
     * @return 影响行数
     */
    @Update("""
            UPDATE t_reservation_order
            SET status = #{toStatus},
                cancel_reason = #{cancelReason},
                cancel_time = NOW(),
                version = version + 1,
                update_time = NOW()
            WHERE id = #{orderId}
              AND status = #{fromStatus}
              AND deleted = 0
            """)
    int updateStatusWithCancelCas(@Param("orderId") Long orderId,
                                  @Param("fromStatus") Integer fromStatus,
                                  @Param("toStatus") Integer toStatus,
                                  @Param("cancelReason") Integer cancelReason);

    /**
     * <b>支付成功回调的 CAS 更新</b>。
     *
     * <p>⚠️ 条件里用 {@code status IN (10, 20)} 而不是单一状态 20。
     * <b>其中的 10 是防御性冗余</b>：{@code createPayment} 中「CAS 10→20」与
     * 「插入支付流水」在<b>同一事务</b>内，因此回调能查到流水时订单必然已是 20，
     * 10 实际不会命中。保留它是为了兜住「数据被人工改回 10」这类异常场景。</p>
     *
     * @param orderId   订单 ID
     * @param toStatus  目标状态（通常是 30 已支付）
     * @param payTime   支付时间
     * @return 影响行数
     */
    @Update("""
            UPDATE t_reservation_order
            SET status = #{toStatus},
                pay_time = #{payTime},
                version = version + 1,
                update_time = NOW()
            WHERE id = #{orderId}
              AND status IN (10, 20)
              AND deleted = 0
            """)
    int updateStatusForPaidCas(@Param("orderId") Long orderId,
                               @Param("toStatus") Integer toStatus,
                               @Param("payTime") LocalDateTime payTime);

    /**
     * <b>扫描超时未支付订单</b> —— 定时兜底任务使用。
     *
     * <p><b>为什么需要这个兜底任务</b>：超时取消依赖 MQ 延时消息，
     * 但消息可能因 Broker 重启、消费失败、死信等原因丢失。
     * 定时扫描是<b>双保险</b>，保证「超时订单一定会被关闭」。</p>
     *
     * <p><b>⚠️ 为什么带 {@code LIMIT}</b>：若某次故障积压了 10 万个超时订单，
     * 一次全查出来会 OOM。分批处理（如每次 200 条）并配合
     * {@code ORDER BY expire_time} 保证「先超时的先处理」。</p>
     *
     * <p><b>⚠️ 该 SQL 的索引</b>：{@code idx_status_expire(status, expire_time)}。
     * status 前缀把扫描范围压到最小，expire_time 用于范围过滤与排序，
     * 两者组合可完全避免回表排序。</p>
     *
     * @param now   当前时间
     * @param limit 单批处理条数
     * @return 超时订单列表（仅含必要字段）
     */
    @Select("""
            SELECT id, order_no, user_id, session_id, ticket_type_id, quantity,
                   status, expire_time
            FROM t_reservation_order
            WHERE status = 10
              AND expire_time < #{now}
              AND deleted = 0
            ORDER BY expire_time ASC
            LIMIT #{limit}
            """)
    List<ReservationOrder> selectTimeoutOrders(@Param("now") LocalDateTime now,
                                               @Param("limit") int limit);

    /**
     * <b>扫描长时间停留在「已受理」的订单</b> —— 出票堆积检测。
     *
     * <p><b>为什么需要它</b>：抢票成功时订单落库为 {@code 0 已受理}，
     * Redis 库存已预扣；随后由 Outbox 投递线程发出出票消息，
     * 消费者把订单推进到 {@code 10 待支付} 并扣减 DB 库存。
     * 正常情况下这是<b>秒级</b>完成的。</p>
     *
     * <p>若订单长期停留在 {@code 0}，说明<b>出票链路卡住了</b>
     * （MQ 消息丢失、消费者持续异常、Outbox 重试耗尽等）——
     * 表现为「Redis 库存被占用但订单没生成」，用户看到的是「有票却抢不到」。</p>
     *
     * <p><b>⚠️ 为什么不用 {@code t_ticket_type.locked_stock} 判断</b>：
     * 该字段为「预扣 → 出票」两阶段流程设计，而本项目实际采用单阶段
     * （出票时直接扣减），因此 {@code locked_stock} 恒为 0，用它判断会永远查不到异常。
     * 改用订单状态判断，语义更直接，也不依赖已废弃的字段。</p>
     *
     * <p><b>索引</b>：{@code idx_status_expire(status, expire_time)} 提供 status 前缀；
     * {@code status = 0} 的订单在正常情况下秒级流转，基数极小，回表过滤成本可忽略。</p>
     *
     * @param deadline 超时阈值（创建时间早于该值的订单视为堆积）
     * @param limit    单批处理条数
     * @return 堆积订单列表（仅含必要字段）
     */
    @Select("""
            SELECT id, order_no, user_id, session_id, ticket_type_id, quantity,
                   status, create_time
            FROM t_reservation_order
            WHERE status = 0
              AND create_time < #{deadline}
              AND deleted = 0
            ORDER BY create_time ASC
            LIMIT #{limit}
            """)
    List<ReservationOrder> selectStaleCreatedOrders(@Param("deadline") LocalDateTime deadline,
                                                    @Param("limit") int limit);

    /**
     * 统计某场次某状态下的订单数量。
     *
     * <p>⚠️ 该方法仅用于<b>小规模校验</b>（如限购额度对账）。
     * 看板类的大范围统计必须走预聚合表 {@code t_daily_stat}，
     * 否则大表 COUNT 会拖垮数据库。</p>
     *
     * @param sessionId 场次 ID
     * @param status    订单状态
     * @return 订单数量
     */
    @Select("""
            SELECT COUNT(*)
            FROM t_reservation_order
            WHERE session_id = #{sessionId}
              AND status = #{status}
              AND deleted = 0
            """)
    long countBySessionAndStatus(@Param("sessionId") Long sessionId,
                                 @Param("status") Integer status);
}
