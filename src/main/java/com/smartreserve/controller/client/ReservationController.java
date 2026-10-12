package com.smartreserve.controller.client;

import com.alibaba.csp.sentinel.annotation.SentinelResource;
import com.alibaba.csp.sentinel.slots.block.BlockException;
import com.smartreserve.common.annotation.RateLimit;
import com.smartreserve.common.context.UserContext;
import com.smartreserve.common.result.PageResult;
import com.smartreserve.common.result.Result;
import com.smartreserve.common.result.ResultCode;
import com.smartreserve.config.SentinelConfig;
import com.smartreserve.dto.reservation.ReservationQueryDTO;
import com.smartreserve.dto.reservation.ReservationSubmitDTO;
import com.smartreserve.service.ReservationOrderService;
import com.smartreserve.service.WaitlistService;
import com.smartreserve.vo.reservation.ReservationOrderVO;
import com.smartreserve.vo.reservation.WaitlistVO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 预约接口（C端）
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Validated
@RestController
@RequestMapping("/api/reservation")
@RequiredArgsConstructor
@Tag(name = "C端-预约", description = "抢票、取消、支付、候补、订单查询")
public class ReservationController {

    private final ReservationOrderService reservationOrderService;
    private final WaitlistService waitlistService;

    // ==================================================================================
    //  一、抢票（核心接口）
    // ==================================================================================

    /**
     * 提交预约（抢票）
     *
     * <p><b>⚠️ 这是全系统最重要的接口</b>，限流配置了两层：</p>
     * <ol>
     *   <li>{@code @RateLimit}：按用户维度，单用户每秒最多 5 次（防连点、防脚本）</li>
     *   <li>{@code @SentinelResource}：单机总量限流（防整体流量洪峰打垮后端）</li>
     * </ol>
     *
     * @param dto 预约参数
     * @return 订单号
     */
    @Operation(summary = "提交预约（抢票）",
            description = "提交预约请求。成功返回订单号与支付倒计时；"
                    + "库存不足返回「已售罄」；同一 requestId 重复提交会被幂等拦截")
    // 一秒5次限流
    @RateLimit(key = "reservation:submit", limit = 5, window = 1,
            dimension = RateLimit.Dimension.USER,
            message = "操作过于频繁，请稍后再试")
    // 第二层限流：Sentinel 按【单机总量】限制抢票接口 QPS（当前配 100 QPS）。
    @SentinelResource(value = SentinelConfig.RESOURCE_RESERVATION_SUBMIT,
            blockHandler = "submitBlockHandler")
    @PostMapping("/submit")
    // 抢票接口的入口 —— 注意它非常薄：校验入参 + 取用户身份 + 转发给 Service。
    public Result<String> submitReservation(@Valid @RequestBody ReservationSubmitDTO dto) {
        Long userId = currentUserId(); // 获取当前登录用户ID

        log.info("[抢票请求] userId={}, sessionId={}, ticketTypeId={}, quantity={}, requestId={}",
                userId, dto.getSessionId(), dto.getTicketTypeId(),
                dto.getQuantity(), dto.getRequestId());

        // 把请求转交给 Service 执行抢票主链路，返回订单号。
        // 是「防重复下单」的关键凭证。所以前端必须在【首次点击时生成一次并复用】，重试不能换新值，否则幂等失效。
        String orderNo = reservationOrderService.submitReservation(
                userId,
                dto.getSessionId(),
                dto.getTicketTypeId(),
                dto.getQuantity(),
                dto.getRequestId());  //客户端生成的幂等号

        return Result.ok(orderNo, "预约成功，请在 15 分钟内完成支付");
    }

    /**
     * <b>Sentinel 限流处理函数</b>。
     *
     * <p>⚠️ 签名必须与 {@link #submitReservation} <b>完全一致</b>，
     * 并在末尾多一个 {@code BlockException} 参数。</p>
     *
     * <p>参数 {@code dto} 用不上，但<b>必须保留</b> —— 删掉会导致签名不匹配，
     * 触发限流时报 {@code NoSuchMethodException}。</p>
     *
     * @param dto   原方法参数（保留以满足签名要求）
     * @param ex    Sentinel 抛出的 BlockException
     * @return 限流响应
     */
    // 【这个方法在干嘛】Sentinel 的限流兜底方法：请求被限流时，由它来生成返回值（而不是抛异常）。
    //   ① 签名有硬要求：参数必须与原方法【完全一致】，末尾多一个 BlockException ——
    //      签名对不上会报 NoSuchMethodException，而且是运行到限流那一刻才暴露，所以这里刻意声明成 static 并保留全部参数。
    //   ② 返回码用 429（TOO_MANY_REQUESTS），让前端能识别「是限流」而不是「系统错误」，从而提示「稍后重试」。
    public static Result<String> submitBlockHandler(ReservationSubmitDTO dto, BlockException ex) {
        log.warn("[Sentinel限流] 抢票接口被限流: resource={}, rule={}",
                ex.getRule() == null ? "unknown" : ex.getRule().getResource(),
                ex.getClass().getSimpleName());
        return Result.fail(ResultCode.TOO_MANY_REQUESTS, "当前抢票人数过多，请稍后重试");
    }

    // ==================================================================================
    //  二、订单查询与操作
    // ==================================================================================

    /**
     * 查询订单详情。
     *
     * @param orderNo 订单号
     * @return 订单详情
     */
    @Operation(summary = "订单详情", description = "查询预约单详情，含状态、倒计时、可执行操作")
    @GetMapping("/detail/{orderNo}")
    public Result<ReservationOrderVO> getOrderDetail(
            @Parameter(description = "订单号", required = true)
            @PathVariable String orderNo) {

        ReservationOrderVO vo = reservationOrderService.getOrderDetail(currentUserId(), orderNo);
        return Result.ok(vo);
    }

    /**
     * 分页查询「我的预约」。
     *
     * @param query 查询条件
     * @return 订单分页结果
     */
    @Operation(summary = "我的预约", description = "分页查询当前用户的预约单列表")
    @GetMapping("/my")
    public Result<PageResult<ReservationOrderVO>> myOrders(@Valid ReservationQueryDTO query) {
        // ⚠️ userId 来自 JWT，不是 query 里的 —— 防水平越权
        PageResult<ReservationOrderVO> page =
                reservationOrderService.pageMyOrders(currentUserId(), query);
        return Result.ok(page);
    }

    /**
     * 取消预约。
     *
     * @param orderNo 订单号
     * @return 操作结果
     */
    @Operation(summary = "取消预约", description = "取消未支付的预约单，库存与限购额度会立即释放")
    @PostMapping("/cancel/{orderNo}")
    public Result<Void> cancelReservation(
            @Parameter(description = "订单号", required = true)
            @PathVariable String orderNo) {

        reservationOrderService.cancelReservation(currentUserId(), orderNo);
        return Result.ok(null, "已取消预约");
    }

    // ==================================================================================
    //  三、支付
    // ==================================================================================

    /**
     * 发起支付。
     *
     * @param orderNo 订单号
     * @param channel 支付渠道（1 微信 / 2 支付宝 / 3 模拟）
     * @return 我方支付单号
     */
    @Operation(summary = "发起支付", description = "发起支付，返回我方支付单号。学习项目使用模拟支付渠道")
    @PostMapping("/pay/{orderNo}")
    public Result<String> createPayment(
            @Parameter(description = "订单号", required = true)
            @PathVariable String orderNo,
            @Parameter(description = "支付渠道：1微信 2支付宝 3模拟支付")
            @RequestParam(required = false, defaultValue = "3") Integer channel) {

        String outTradeNo = reservationOrderService.createPayment(currentUserId(), orderNo, channel);
        return Result.ok(outTradeNo, "支付已发起");
    }

    /**
     * <b>模拟支付成功</b>（学习项目专用，模拟渠道回调）。
     *
     * <p><b>⚠️ 生产环境必须关闭</b>（{@code biz.reservation.mock-payment-enabled=false}），
     * 否则任何人都能「免费」把订单改成已支付。</p>
     *
     * <p><b>为什么模拟支付的技术价值与真实对接等价</b>：
     * 它走的是<b>完全相同</b>的代码路径（{@code OrderPaymentService#handlePaymentCallback}），
     * 覆盖了「幂等、金额校验、状态流转」三个核心技术点。
     * 真实对接只是多一个「验签」步骤。</p>
     *
     * @param outTradeNo 我方支付单号
     * @return 操作结果
     */
    @Operation(summary = "模拟支付成功",
            description = "⚠️ 学习项目专用。模拟支付渠道的回调，把订单置为已支付。"
                    + "生产环境必须通过 biz.reservation.mock-payment-enabled=false 关闭")
    // 【这个接口在干嘛】模拟支付渠道的回调（学习项目专用）。
    //   ① ⚠️ 生产环境必须关闭：它由配置项 biz.reservation.mock-payment-enabled 控制，
    //      否则任何人都能调用它「免费」把订单改成已支付；
    //   ② 它的技术价值在于：最终调用的是与真实回调【完全相同】的 OrderPaymentService.handlePaymentCallback，
    //      所以幂等、金额校验、状态流转这些关键逻辑都被真实覆盖了，模拟的只是「渠道验签」那一步。
    @PostMapping("/mock-pay/{outTradeNo}")
    public Result<Void> mockPaySuccess(
            @Parameter(description = "我方支付单号", required = true)
            @PathVariable String outTradeNo) {

        reservationOrderService.mockPaySuccess(outTradeNo);
        return Result.ok(null, "支付成功");
    }

    // ==================================================================================
    //  四、候补队列
    // ==================================================================================

    /**
     * 加入候补队列。
     *
     * @param sessionId    场次 ID
     * @param ticketTypeId 票种 ID
     * @return 候补信息（含排队位次）
     */
    @Operation(summary = "加入候补",
            description = "场次售罄后加入候补队列。有人取消时系统会按排队顺序自动递补并通知")
    // 【这行注解在干嘛】候补接口的限流：按用户每秒最多 3 次（比抢票更严）。
    //   ① 为什么候补要比抢票更严：候补队列本身是低频操作，用户狂点只会让队列频繁增删、放大 Redis 压力；
    //   ② 限流阈值按接口配置（@RateLimit 的 limit 属性）而不是全局一个值 ——
    //      不同接口的业务重要性不同，一刀切要么管不住要么误伤。
    @RateLimit(key = "waitlist:join", limit = 3, window = 1,
            dimension = RateLimit.Dimension.USER)
    @PostMapping("/waitlist/join")
    public Result<WaitlistVO> joinWaitlist(
            @Parameter(description = "场次ID", required = true) @RequestParam Long sessionId,
            @Parameter(description = "票种ID", required = true) @RequestParam Long ticketTypeId) {

        WaitlistVO vo = waitlistService.joinWaitlist(currentUserId(), sessionId, ticketTypeId);
        return Result.ok(vo, "已加入候补队列");
    }

    /**
     * 退出候补队列。
     *
     * @param sessionId    场次 ID
     * @param ticketTypeId 票种 ID
     * @return 操作结果
     */
    @Operation(summary = "退出候补", description = "主动退出候补队列")
    @PostMapping("/waitlist/quit")
    public Result<Void> quitWaitlist(
            @Parameter(description = "场次ID", required = true) @RequestParam Long sessionId,
            @Parameter(description = "票种ID", required = true) @RequestParam Long ticketTypeId) {

        waitlistService.quitWaitlist(currentUserId(), sessionId, ticketTypeId);
        return Result.ok(null, "已退出候补队列");
    }

    /**
     * 查询候补状态。
     *
     * @param sessionId    场次 ID
     * @param ticketTypeId 票种 ID
     * @return 候补信息（未候补时 data 为 null）
     */
    @Operation(summary = "候补状态", description = "查询当前用户在该场次的候补状态与排队位次")
    @GetMapping("/waitlist/status")
    public Result<WaitlistVO> getWaitlistStatus(
            @Parameter(description = "场次ID", required = true) @RequestParam Long sessionId,
            @Parameter(description = "票种ID", required = true) @RequestParam Long ticketTypeId) {

        WaitlistVO vo = waitlistService.getWaitlistStatus(currentUserId(), sessionId, ticketTypeId);
        return Result.ok(vo);
    }

    // ==================================================================================
    //  私有辅助方法
    // ==================================================================================

    /**
     * 获取当前登录用户 ID。
     *
     * <p><b>⚠️ 数据来源必须是 JWT，绝不能是请求参数</b>：
     * 若从请求参数接收 {@code userId}，用户改成别人的 ID 就能操作他人订单
     * —— 这是典型的<b>水平越权漏洞</b>。</p>
     *
     * @return 当前登录用户 ID
     */
    private Long currentUserId() {
        return UserContext.requireUserId();
    }
}
