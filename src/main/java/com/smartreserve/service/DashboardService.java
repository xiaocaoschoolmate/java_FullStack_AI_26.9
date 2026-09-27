package com.smartreserve.service;

import com.smartreserve.vo.admin.DailyOrderVO;
import com.smartreserve.vo.admin.DashboardStatsVO;
import com.smartreserve.vo.admin.TopSessionVO;

import java.util.List;

/**
 * 运营看板服务。
 *
 * <p><b>⚠️ 本服务的所有查询都只读预聚合表 t_daily_stat（外加 t_user 的 count），
 * 不碰订单明细表</b> —— 这是「看板不能拖垮主链路」的架构约束。
 * 数据由 {@code DailyStatRollupTask} 定时汇总。</p>
 *
 * <p>代价：看板数据有最长 5 分钟的延迟。对运营看板而言完全可接受
 * （它看的是趋势，不是实时大盘）；若将来确有实时需求，
 * 应单独做「实时小窗口 + 预聚合历史」的混合查询，而不是回退到扫订单表。</p>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
public interface DashboardService {

    /** 顶部统计卡片：总用户数 / 总订单数 / 总营收 / AI 对话数 */
    DashboardStatsVO getStats();

    /** 最近 N 天的下单量与营收趋势（缺失的日期补 0，保证图表 x 轴连续） */
    List<DailyOrderVO> getDailyOrders(int days);

    /** 热门场次 TOP N（按最近 30 天下单量） */
    List<TopSessionVO> getTopSessions(int limit);
}