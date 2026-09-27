package com.smartreserve.controller.admin;

import com.smartreserve.common.result.Result;
import com.smartreserve.service.DashboardService;
import com.smartreserve.vo.admin.DailyOrderVO;
import com.smartreserve.vo.admin.DashboardStatsVO;
import com.smartreserve.vo.admin.TopSessionVO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 运营端 - 数据看板接口。
 *
 * <p><b>为什么只有查询、没有写接口</b>：看板数据是「派生数据」，
 * 由 {@code DailyStatRollupTask} 定时汇总产生，不接受人工写入 ——
 * 否则一旦有人手工改数，看板就不再可信。</p>
 *
 * <p><b>性能约束</b>：本控制器的三个接口只读预聚合表 {@code t_daily_stat}
 * （外加 {@code t_user} 的 count），<b>不触碰订单明细表</b>，
 * 所以运营刷新看板不会影响抢票链路的数据库资源。</p>
 *
 * <p><b>数据时效</b>：聚合任务 5 分钟一次，因此看板数据最长滞后 5 分钟。
 * 这是刻意的取舍 —— 看板看趋势，不需要实时。</p>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Validated
@RestController
    // 【这个类在干嘛】运营数据看板的三个只读接口：统计卡片 / 订单趋势 / 热门场次。
    //   ① 为什么只有查询、没有写接口：看板数据是「派生数据」，由 DailyStatRollupTask 定时汇总产生；
    //      一旦开放人工写入，看板就不再可信了（谁也说不清某个数字是算出来的还是改出来的）。
    //   ② 性能约束：三个接口只读预聚合表 t_daily_stat（外加 t_user 的 count），【不触碰订单明细表】，
    //      所以运营反复刷新看板不会影响抢票链路的数据库资源 —— 这是「看板不能拖垮主链路」的硬约束。
@RequestMapping("/api/admin/dashboard")
@RequiredArgsConstructor
@Tag(name = "运营端-数据看板", description = "统计卡片、订单趋势、热门场次")
public class DashboardController {

    private final DashboardService dashboardService;

    /**
     * 顶部统计卡片。
     *
     * @return 总用户数 / 总订单数 / 总营收（元） / AI 对话数
     */
    @Operation(summary = "统计卡片", description = "总用户数、总订单数、总营收、AI 对话数")
    // 【这个接口在干嘛】返回顶部四个统计卡片：总用户数 / 总订单数 / 总营收 / AI 对话数。
    //   ① 数据源刻意分两半：用户数实时 count 业务表（量小），订单与营收走预聚合表（量大、可延迟）；
    //   ② 时效说明：预聚合任务 5 分钟跑一次，所以看板数据最长滞后 5 分钟 ——
    //      对「看趋势」的运营面板完全够用，换来的是查询恒定毫秒级。
    @GetMapping("/stats")
    public Result<DashboardStatsVO> stats() {
        return Result.ok(dashboardService.getStats());
    }

    /**
     * 近 N 日订单趋势（缺失日期补 0）。
     *
     * @param days 天数，默认 7，上限 90
     */
    @Operation(summary = "订单趋势", description = "近 N 日的下单量与营收，用于折线图/柱状图")
    // 【这个接口在干嘛】返回最近 N 天的「下单量 + 营收」趋势点，供前端 ECharts 画折线/柱状图。
    //   ① 参数用 @Min/@Max 夹紧（1~90）：days 直接参与 SQL 的日期计算，不限制就可能被人传极大值扫全表；
    //   ② 为什么用 @RequestParam 而不是路径参数：它是「过滤条件」而非资源标识，且带默认值（不传就是 7 天）。
    //   ③ 后端会按天补 0，保证返回的列表长度恒等于天数 —— 缺失日期若直接跳过，前端 x 轴会缺档、折线错位。
    @GetMapping("/daily-orders")
    public Result<List<DailyOrderVO>> dailyOrders(
            @Parameter(description = "统计天数（1~90，默认 7）")
            @RequestParam(required = false, defaultValue = "7")
            @Min(value = 1, message = "统计天数不能小于 1")
            @Max(value = 90, message = "统计天数不能超过 90") Integer days) {

        return Result.ok(dashboardService.getDailyOrders(days));
    }

    /**
     * 热门场次 TOP N（按最近 30 天下单量）。
     *
     * @param limit 条数，默认 5，上限 20
     */
    @Operation(summary = "热门场次", description = "按最近 30 天下单量排序的场次 TOP N")
    // 【这个接口在干嘛】返回最近 30 天下单量最高的场次 TOP N，用于看板右侧排行。
    //   ① 为什么限定 30 天窗口：全量统计会让排行永远被历史爆款占着，看不出近期表现；
    //   ② limit 也做了 @Min/@Max 夹紧：它直接进 SQL 的 LIMIT，不限制就等于开放了一个「任意放大查询」的开关；
    //   ③ 标题是服务层用 selectBatchIds 批量回查后拼上的，没有 join 业务表。
    @GetMapping("/top-sessions")
    public Result<List<TopSessionVO>> topSessions(
            @Parameter(description = "返回条数（1~20，默认 5）")
            @RequestParam(required = false, defaultValue = "5")
            @Min(value = 1, message = "条数不能小于 1")
            @Max(value = 20, message = "条数不能超过 20") Integer limit) {

        return Result.ok(dashboardService.getTopSessions(limit));
    }
}
