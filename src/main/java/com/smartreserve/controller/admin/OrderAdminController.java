package com.smartreserve.controller.admin;

import com.smartreserve.common.result.PageResult;
import com.smartreserve.common.result.Result;
import com.smartreserve.dto.reservation.ReservationQueryDTO;
import com.smartreserve.service.ReservationOrderService;
import com.smartreserve.vo.reservation.ReservationOrderVO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 订单查询接口（运营端）
 *
 * <p><b>职责</b>：让运营能跨用户查询订单 —— 补上 W3「预约闭环」缺的最后一块。
 * 在此之前，运营端只有场次管理、看板、知识库，<b>看不到用户下的单</b>。</p>
 *
 * <p><b>⚠️ 本 Controller 下所有接口都是只读的</b>：
 * 订单是资金相关数据，运营端<b>不提供</b>「改状态 / 改金额」的接口 ——
 * 状态流转只能由业务链路驱动（支付回调、超时任务、退款流程）。
 * 需要人工干预的场景（如 90 异常订单）应走独立的审批流程，不在本接口范围内。</p>
 *
 * <p><b>鉴权是本设计成立的前提</b>：{@code /api/admin/**} 由 {@code AuthInterceptor}
 * 强制校验运营身份，C 端 token 打不进来。正因如此，
 * {@code pageOrdersForAdmin} 才敢「不按 userId 过滤」——
 * 这个条件一旦挪到 C 端接口上就是水平越权漏洞。</p>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Validated
@RestController
@RequestMapping("/api/admin/order")
@RequiredArgsConstructor
@Tag(name = "运营端-订单查询", description = "跨用户查询预约订单（只读）")
public class OrderAdminController {

    private final ReservationOrderService reservationOrderService;

    /**
     * 分页查询订单（可跨用户，多条件筛选）。
     *
     * <p>参数直接绑定到 {@link ReservationQueryDTO}（它继承 {@code PageQuery}，
     * 所以 {@code current} / {@code size} 也一并绑定），
     * 无需逐个 {@code @RequestParam} —— 字段增删只改 DTO 一处。</p>
     *
     * @param query 查询条件（全部可空，不传即不加该筛选条件）
     * @return 订单分页结果
     */
    @Operation(summary = "订单列表（运营端）",
            description = "分页查询所有用户的订单。支持按状态、场次、订单号、用户ID、创建时间范围筛选")
    @GetMapping("/list")
    public Result<PageResult<ReservationOrderVO>> listOrders(ReservationQueryDTO query) {
        return Result.ok(reservationOrderService.pageOrdersForAdmin(query));
    }

    /**
     * 查询订单详情（不校验归属）。
     *
     * @param orderNo 订单号
     * @return 订单详情
     */
    @Operation(summary = "订单详情（运营端）",
            description = "按订单号查询详情。与 C 端不同，这里不校验订单归属（运营需要查任何人的单）")
    @GetMapping("/detail/{orderNo}")
    public Result<ReservationOrderVO> getOrderDetail(
            @Parameter(description = "订单号", required = true) @PathVariable String orderNo) {
        return Result.ok(reservationOrderService.getOrderDetailForAdmin(orderNo));
    }
}
