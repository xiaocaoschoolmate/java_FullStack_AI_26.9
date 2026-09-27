package com.smartreserve.mapper;

import com.smartreserve.vo.admin.DailyStatRowVO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 统计「数据源」Mapper —— 只给 {@code DailyStatRollupTask} 使用。
 *
 * <p><b>⚠️ 为什么要单独一个 Mapper 而不是塞进 ReservationOrderMapper</b>：
 * 本类的查询是<b>大范围聚合扫描</b>，是「看板类」的脏活。
 * 单独成类后，review 时一眼就能看出「哪些 SQL 在扫全表」，
 * 也方便未来把这类查询整体迁到只读从库（改数据源即可，不动业务 Mapper）。</p>
 *
 * <p><b>状态码说明</b>（与 {@code OrderStatus} 枚举保持一致，SQL 里只能写字面量所以在此注释）：
 * 30 已支付 / 40 已核销 视为「支付成功」；50 已取消 / 60 超时关闭 视为「取消」；80 已退款。</p>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Mapper
public interface StatSourceMapper {

    /**
     * 按场次聚合某一天的下单/支付/取消/退款数据。
     *
     * @param start 统计窗口起点（含）
     * @param end   统计窗口终点（不含）
     */
    @Select("""
            SELECT
                session_id                                                        AS sessionId,
                COUNT(*)                                                          AS orderCnt,
                SUM(CASE WHEN status IN (30, 40) THEN 1 ELSE 0 END)               AS paidCnt,
                COALESCE(SUM(CASE WHEN status IN (30, 40) THEN total_amount_cent ELSE 0 END), 0) AS paidAmountCent,
                SUM(CASE WHEN status IN (50, 60) THEN 1 ELSE 0 END)               AS cancelCnt,
                SUM(CASE WHEN status = 80 THEN 1 ELSE 0 END)                      AS refundCnt
            FROM t_reservation_order
            WHERE deleted = 0
              AND create_time >= #{start}
              AND create_time < #{end}
            GROUP BY session_id
            """)
    List<DailyStatRowVO> aggregateOrdersBySession(@Param("start") LocalDateTime start,
                                                  @Param("end") LocalDateTime end);

    /** 累计注册用户数（t_user 数据量小，直接 count；用户表不进预聚合表） */
    @Select("SELECT COUNT(*) FROM t_user WHERE deleted = 0")
    long countUsers();
}