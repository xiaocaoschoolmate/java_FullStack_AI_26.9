package com.smartreserve.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.smartreserve.entity.StockFlow;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * 库存流水 Mapper
 *
 * <p><b>职责</b>：库存流水的写入与对账查询。</p>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Mapper
public interface StockFlowMapper extends BaseMapper<StockFlow> {

    /**
     * <b>按票种查询库存流水</b> —— 排查「幽灵库存」时使用。
     *
     * <p><b>典型排查场景</b>：运营反馈「这个场次只卖了 10 张却显示售罄」。
     * 把该票种的流水按时间正序列出来，逐笔核对
     * 「预扣 / 释放 / 扣减 / 回补」是否配对，就能定位到异常的那一笔。</p>
     *
     * @param sessionId    场次 ID
     * @param ticketTypeId 票种 ID
     * @param limit        查询条数上限
     * @return 库存流水列表（按时间正序）
     */
    @Select("""
            SELECT *
            FROM t_stock_flow
            WHERE session_id = #{sessionId}
              AND ticket_type_id = #{ticketTypeId}
              AND deleted = 0
            ORDER BY id ASC
            LIMIT #{limit}
            """)
    List<StockFlow> selectByTicketType(@Param("sessionId") Long sessionId,
                                       @Param("ticketTypeId") Long ticketTypeId,
                                       @Param("limit") int limit);

    /**
     * <b>对账断言查询</b>：统计某票种「DB 扣减」的累计净额。
     *
     * <p><b>这是「证明没有超卖」的可执行证据</b>：
     * 该值必须恒等于 {@code t_ticket_type.sold_stock}，
     * 且必须 ≤ {@code total_stock}。对账任务每天校验并告警。</p>
     *
     * <pre>{@code
     * // 对账断言：流水累计净额 == 当前已售库存
     * long netFromFlow = stockFlowMapper.sumDeductionNet(sessionId, ticketTypeId);
     * TicketType tt = ticketTypeMapper.selectById(ticketTypeId);
     * Assert.isTrue(netFromFlow == tt.getSoldStock(), "库存流水与已售库存不一致！");
     * }</pre>
     *
     * <p><b>⚠️ 为什么用 {@code COALESCE} 包一层</b>：
     * 若无匹配记录，{@code SUM} 返回 {@code NULL} 而非 0，
     * Java 侧映射到 {@code long} 会抛 {@code NullPointerException}。
     * {@code COALESCE(SUM(...), 0)} 是处理聚合空值的标准写法。</p>
     *
     * @param sessionId    场次 ID
     * @param ticketTypeId 票种 ID
     * @return 扣减类流水的累计净额（正数表示净扣减）
     */
    @Select("""
            SELECT COALESCE(SUM(CASE WHEN change_type = 3 THEN change_num ELSE 0 END), 0)
                 - COALESCE(SUM(CASE WHEN change_type = 4 THEN change_num ELSE 0 END), 0)
            FROM t_stock_flow
            WHERE session_id = #{sessionId}
              AND ticket_type_id = #{ticketTypeId}
              AND deleted = 0
            """)
    long sumDeductionNet(@Param("sessionId") Long sessionId,
                         @Param("ticketTypeId") Long ticketTypeId);
}
