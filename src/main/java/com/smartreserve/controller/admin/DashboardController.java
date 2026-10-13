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
 * 运营端 - 数据看板接口
 * 运营数据看板的三个只读接口：统计卡片 / 订单趋势 / 热门场次
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Validated
@RestController
@RequestMapping("/api/admin/dashboard")
@RequiredArgsConstructor
@Tag(name = "运营端-数据看板", description = "统计卡片、订单趋势、热门场次")
public class DashboardController {

    private final DashboardService dashboardService;

    /**
     * 顶部统计卡片  总用户数 / 总订单数 / 总营收 / AI 对话数
     *
     * @return 总用户数 / 总订单数 / 总营收（元） / AI 对话数
     */
    @Operation(summary = "统计卡片", description = "总用户数、总订单数、总营收、AI 对话数")
    @GetMapping("/stats")
    public Result<DashboardStatsVO> stats() {
        return Result.ok(dashboardService.getStats());
    }

    /**
     * 近 N 日订单趋势（缺失日期补 0）供前端 ECharts 画折线/柱状图
     *
     * @param days 天数，默认 7，上限 90
     */
    @Operation(summary = "订单趋势", description = "近 N 日的下单量与营收，用于折线图/柱状图")
    @GetMapping("/daily-orders")
    public Result<List<DailyOrderVO>> dailyOrders(
            @Parameter(description = "统计天数（1~90，默认 7）")
            @RequestParam(required = false, defaultValue = "7")
            @Min(value = 1, message = "统计天数不能小于 1")
            @Max(value = 90, message = "统计天数不能超过 90") Integer days) {

        return Result.ok(dashboardService.getDailyOrders(days));
    }

    /**
     * 热门场次 TOP N（按最近 30 天下单量）  看板右侧排行
     *
     * @param limit 条数，默认 5，上限 20
     */
    @Operation(summary = "热门场次", description = "按最近 30 天下单量排序的场次 TOP N")
    @GetMapping("/top-sessions")
    public Result<List<TopSessionVO>> topSessions(
            @Parameter(description = "返回条数（1~20，默认 5）")
            @RequestParam(required = false, defaultValue = "5")
            @Min(value = 1, message = "条数不能小于 1")
            @Max(value = 20, message = "条数不能超过 20") Integer limit) {

        return Result.ok(dashboardService.getTopSessions(limit));
    }
}
