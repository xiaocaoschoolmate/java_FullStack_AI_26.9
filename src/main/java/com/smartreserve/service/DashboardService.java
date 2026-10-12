package com.smartreserve.service;

import com.smartreserve.vo.admin.DailyOrderVO;
import com.smartreserve.vo.admin.DashboardStatsVO;
import com.smartreserve.vo.admin.TopSessionVO;

import java.util.List;

/**
 * 运营看板服务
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