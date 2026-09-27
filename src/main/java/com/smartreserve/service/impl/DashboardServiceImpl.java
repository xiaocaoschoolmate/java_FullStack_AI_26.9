package com.smartreserve.service.impl;

import com.smartreserve.entity.DailyStat;
import com.smartreserve.entity.SessionInfo;
import com.smartreserve.mapper.DailyStatMapper;
import com.smartreserve.mapper.SessionInfoMapper;
import com.smartreserve.mapper.StatSourceMapper;
import com.smartreserve.service.DashboardService;
import com.smartreserve.vo.admin.DailyOrderVO;
import com.smartreserve.vo.admin.DashboardStatsVO;
import com.smartreserve.vo.admin.DashboardTotalsVO;
import com.smartreserve.vo.admin.TopSessionRowVO;
import com.smartreserve.vo.admin.TopSessionVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 运营看板服务实现。
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DashboardServiceImpl implements DashboardService {

    /** 趋势图最多允许查询的天数（防御性上限，避免有人传 days=100000 把库拖垮） */
    // 【这个常量在干嘛】趋势图允许查询的最大天数上限（防御性上限）。
    //   ① 为什么需要：接口参数 days 由前端传入，如果传 days=100000，SQL 会去聚合十万天的数据 —— 这是典型的「参数没护栏」。
    //   ② 怎么用：下面 getDailyOrders 里 Math.min(Math.max(days,1), MAX_TREND_DAYS) 把入参夹在 [1,90] 之间。
    private static final int MAX_TREND_DAYS = 90;

    /** 热门场次的统计回溯窗口 */
    private static final int TOP_SESSION_WINDOW_DAYS = 30;

    /** 热门场次最多返回条数 */
    private static final int MAX_TOP_LIMIT = 20;

    private final StatSourceMapper statSourceMapper;
    private final DailyStatMapper dailyStatMapper;
    private final SessionInfoMapper sessionInfoMapper;

    @Override
    @Transactional(readOnly = true)
    // 【这个方法在干嘛】返回看板顶部四个统计卡片的数据：总用户数、总订单数、总营收、AI 对话数。
    //   ① 数据来源刻意分成两半：用户数走业务表（实时、量小），订单与营收走预聚合表（量大、可延迟）。
    //   ② 空值兜底：预聚合表可能还没有数据（比如刚启动、任务还没跑第一轮），所以每个字段都判 null 回落到 0L，
    //      否则前端拿到 null 会显示成空白或 NaN。
    public DashboardStatsVO getStats() {
        DashboardStatsVO vo = new DashboardStatsVO();

        // 用户表不在预聚合表里（数据量小、且需要「总数」而非趋势），直接 count
        // 【这行代码在干嘛】统计总用户数。
        //   ① 为什么这张表直接 count 而不走预聚合表：用户表数据量小、也不像订单那样高频写入，
        //      而且「总用户数」要的是实时值，没必要为它建预聚合。
        //   ② 注意这是唯一一处「看板直接查业务表」的地方 —— 因为它扫的是 t_user 而不是订单表，代价可忽略。
        vo.setTotalUsers(statSourceMapper.countUsers());

        // 【这行代码在干嘛】从预聚合表取「累计下单量 / 累计营收 / 累计 AI 问答量」。
        //   ① 为什么读预聚合表而不是 SUM 订单表：订单表是写多读多的核心表，大范围聚合会与抢票请求争抢 IO 和缓冲池；
        //      预聚合表只有几十行，查询恒定毫秒级。数据由 DailyStatRollupTask 每 5 分钟汇总一次。
        //   ② 代价：看板数据最长滞后 5 分钟 —— 对「看趋势」的运营面板完全可接受。
        DashboardTotalsVO totals = dailyStatMapper.selectGlobalTotals();
        long orderCount = totals == null || totals.getTotalOrders() == null ? 0L : totals.getTotalOrders();
        long amountCent = totals == null || totals.getTotalRevenueCent() == null ? 0L : totals.getTotalRevenueCent();
        long aiChats = totals == null || totals.getTotalAiChats() == null ? 0L : totals.getTotalAiChats();

        vo.setTotalOrders(orderCount);
        // 分 → 元：用 BigDecimal.valueOf(long, scale) 精确移位，绝不用 double 相除
        // 【这行代码在干嘛】把「分」转成「元」返回给前端。
        //   ① 为什么用 BigDecimal.valueOf(long, int)：第二个参数是标度，valueOf(5000, 2) = 50.00，是精确的十进制移位。
        //   ② 为什么不用 amountCent / 100.0：double 除法会引入精度误差（如 0.1 的二进制表示不精确），
        //      金额链路上一旦有误差，对账就会出现分位差。
        vo.setTotalRevenue(BigDecimal.valueOf(amountCent, 2));
        vo.setAiChats(aiChats);
        return vo;
    }

    @Override
    @Transactional(readOnly = true)
    // 【这个方法在干嘛】返回最近 N 天「下单量 + 营收」的趋势点，供前端 ECharts 画折线/柱状图。
    //   ① 入参夹紧：用 Math.min(Math.max(days,1), MAX_TREND_DAYS) 把天数限制在 1~90，防止有人传极端值打库。
    //   ② 返回的列表长度恒等于天数（缺失日期补 0）—— 这一点很关键，见下面循环的注释。
    public List<DailyOrderVO> getDailyOrders(int days) {
        int span = Math.min(Math.max(days, 1), MAX_TREND_DAYS);
        LocalDate today = LocalDate.now();
        LocalDate from = today.minusDays(span - 1L);

        // 【这行代码在干嘛】一次查出区间内所有日期的全局汇总行。
        //   ① 为什么用「一次范围查询」而不是循环查每一天：范围查询能用上 uk_stat_date_session 的唯一索引前缀，
        //      循环查就是 N 次网络往返（N+1 的变体）。
        //   ② 这里查的是 session_id = 0 的「全局汇总行」，所以不会和场次明细行重复计算。
        List<DailyStat> rows = dailyStatMapper.selectGlobalRange(from, today);
        Map<LocalDate, DailyStat> byDate = rows.stream()
                .collect(Collectors.toMap(DailyStat::getStatDate, Function.identity(), (a, b) -> b));

        // ⚠️ 必须「按日期逐天补 0」而不是直接返回查询结果：
        //    没有订单的那天在预聚合表里可能根本没有行，
        //    直接返回会让 ECharts 的 x 轴缺档、折线错位。
        List<DailyOrderVO> result = new ArrayList<>(span);
        for (LocalDate date = from; !date.isAfter(today); date = date.plusDays(1)) {
            DailyOrderVO vo = new DailyOrderVO();
            vo.setDate(date);

            DailyStat stat = byDate.get(date);
            long count = stat == null || stat.getOrderCnt() == null ? 0L : stat.getOrderCnt();
            long amountCent = stat == null || stat.getPaidAmountCent() == null ? 0L : stat.getPaidAmountCent();

            vo.setCount(count);
            vo.setRevenue(BigDecimal.valueOf(amountCent, 2));
            result.add(vo);
        }
        return result;
    }

    @Override
    @Transactional(readOnly = true)
    // 【这个方法在干嘛】返回「最近 30 天下单量最高」的场次 TOP N，用于看板右侧排行。
    //   ① 为什么限定 30 天窗口：全量统计会让热门场次永远是历史爆款，看不出近期表现。
    //   ② 为什么 limit 也要夹紧：limit 直接进了 SQL 的 LIMIT（TopSessionRowVO 查询），不限制就可能被人传 limit=100000。
    public List<TopSessionVO> getTopSessions(int limit) {
        int topN = Math.min(Math.max(limit, 1), MAX_TOP_LIMIT);
        LocalDate from = LocalDate.now().minusDays(TOP_SESSION_WINDOW_DAYS - 1L);

        List<TopSessionRowVO> rows = dailyStatMapper.selectTopSessions(from, topN);
        if (rows.isEmpty()) {
            return Collections.emptyList();
        }

        // 标题批量回查（一次 IN 查询），避免 N+1
        List<Long> sessionIds = rows.stream().map(TopSessionRowVO::getSessionId).toList();
        Map<Long, String> titleMap = new HashMap<>(sessionIds.size());
        // 【这行代码在干嘛】用一条 IN 查询把「热门场次的标题」批量捞回来，再在内存里拼装。
        //   ① 为什么不用 join：预聚合表里只有 session_id，场次标题在 t_session；写 join 会把看板查询牵连到业务表。
        //   ② 为什么必须「批量」：如果循环里逐条 selectById，TOP5 就是 5 次往返（N+1 问题）；
        //      批量一次往返，而且 5 个 id 走主键索引，成本极低。
        for (SessionInfo session : sessionInfoMapper.selectBatchIds(sessionIds)) {
            titleMap.put(session.getId(), session.getTitle());
        }

        List<TopSessionVO> result = new ArrayList<>(rows.size());
        for (TopSessionRowVO row : rows) {
            TopSessionVO vo = new TopSessionVO();
            vo.setSessionId(row.getSessionId());
        // 【这行代码在干嘛】给场次标题兜底：如果这个场次已经被删除、查不到标题，就显示「已删除场次」。
        //   为什么不能直接返回 null：前端会渲染出一个空白条目，运营会以为是页面 bug；给个明确文案才能解释得清。
            vo.setTitle(titleMap.getOrDefault(row.getSessionId(), "已删除场次"));
            vo.setOrderCount(row.getOrderCnt() == null ? 0L : row.getOrderCnt());
            result.add(vo);
        }
        return result;
    }
}
