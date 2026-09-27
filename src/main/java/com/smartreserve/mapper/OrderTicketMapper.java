package com.smartreserve.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.smartreserve.entity.OrderTicket;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * 票券明细 Mapper
 *
 * <p><b>职责</b>：票券的持久化操作，含<b>核销 CAS</b>（防重复核销）。</p>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Mapper
public interface OrderTicketMapper extends BaseMapper<OrderTicket> {

    /**
     * <b>核销 CAS 更新</b> —— 防止同一张票被核销两次。
     *
     * <p><b>为什么必须用 CAS</b>：现场检票可能出现
     * ① 用户重复出示二维码；② 检票员误点两次；
     * ③ 多台检票设备并发扫码。</p>
     * <pre>
     *   ❌ 先查后改：
     *      设备A: SELECT status → 1（未核销），通过
     *      设备B: SELECT status → 1（未核销），通过
     *      → 一张票被核销两次，放进去两个人
     *
     *   ✅ CAS：
     *      只有第一个 UPDATE 的影响行数为 1，第二个返回 0 → 提示「该票已核销」
     * </pre>
     *
     * @param ticketId    票券 ID
     * @param checkInBy   核销操作人 ID
     * @return 影响行数。0 表示已被核销或票券无效
     */
    @Update("""
            UPDATE t_order_ticket
            SET status = 2,
                check_in_time = NOW(),
                check_in_by = #{checkInBy},
                version = version + 1,
                update_time = NOW()
            WHERE id = #{ticketId}
              AND status = 1
              AND deleted = 0
            """)
    int checkInCas(@Param("ticketId") Long ticketId,
                   @Param("checkInBy") Long checkInBy);

    /**
     * 按订单查询票券列表。
     *
     * @param orderId 订单 ID
     * @return 票券列表
     */
    @Select("""
            SELECT *
            FROM t_order_ticket
            WHERE order_id = #{orderId}
              AND deleted = 0
            ORDER BY id ASC
            """)
    List<OrderTicket> selectByOrderId(@Param("orderId") Long orderId);

    /**
     * 按票号查询票券（核销扫码用）。
     *
     * <p>⚠️ 走唯一索引 {@code uk_ticket_no}，是最快的查询路径。</p>
     *
     * @param ticketNo 票号
     * @return 票券
     */
    @Select("""
            SELECT *
            FROM t_order_ticket
            WHERE ticket_no = #{ticketNo}
              AND deleted = 0
            """)
    OrderTicket selectByTicketNo(@Param("ticketNo") String ticketNo);

    /**
     * 统计某订单下「未核销」的票券数量。
     *
     * <p><b>用途</b>：订单状态 {@code 30 PAID → 40 USED} 的触发条件是
     * 「该订单下所有票券都已核销」。核销一张票后调用本方法，
     * 若返回 0 则把订单置为已完成。</p>
     *
     * @param orderId 订单 ID
     * @return 未核销票券数量
     */
    @Select("""
            SELECT COUNT(*)
            FROM t_order_ticket
            WHERE order_id = #{orderId}
              AND status = 1
              AND deleted = 0
            """)
    int countUncheckedByOrderId(@Param("orderId") Long orderId);
}
