package com.smartreserve.service;

import com.smartreserve.mq.message.OrderIssueMessage;
import com.smartreserve.mq.message.OrderTimeoutMessage;

/**
 * 预约单服务接口  承载预约主链路的全部业务逻辑：
 *                       预扣 → 落库 → 异步出票 → 支付/超时 → 状态流转
 *
 * @author smart-reserve
 * @since 1.0.0
 */
public interface ReservationOrderService {

    // ==================================================================================
    //  一、同步链路（抢票接口）—— 必须极致快
    // ==================================================================================

    /**
     * 提交预约（抢票）。
     *
     * <p><b>⚠️ 性能约束</b>：本方法的目标 RT 是 <b>10ms 以内</b>。
     * 只能包含「Redis 操作 + 一次 DB 写入」，禁止复杂查询。</p>
     *
     * @param userId       用户 ID
     * @param sessionId    场次 ID
     * @param ticketTypeId 票种 ID
     * @param quantity     数量
     * @param requestId    幂等号
     * @return 订单号
     */
    String submitReservation(Long userId, Long sessionId, Long ticketTypeId,
                             Integer quantity, String requestId);

    /**
     * 取消预约（用户主动取消未支付订单）。
     *
     * @param userId  用户 ID
     * @param orderNo 订单号
     */
    void cancelReservation(Long userId, String orderNo);

    /**
     * 发起支付。
     *
     * @param userId  用户 ID
     * @param orderNo 订单号
     * @param channel 支付渠道
     * @return 支付跳转参数（或模拟支付的支付单号）
     */
    String createPayment(Long userId, String orderNo, Integer channel);

    /**
     * 模拟支付成功（学习项目用）
     *
     * <p><b>⚠️ 生产环境必须通过 {@code biz.reservation.mock-payment-enabled=false} 关闭</b>，
     * 否则任何人都能调用它把订单「免费」改成已支付。</p>
     *
     * <p><b>为什么模拟支付的技术价值与真实对接等价</b>：
     * 它走的是<b>完全相同</b>的代码路径（{@link OrderPaymentService#handlePaymentCallback}），
     * 覆盖了「幂等、金额校验、状态流转」三个核心技术点。
     * 真实对接只是多了一个「验签」步骤，不影响对链路的理解。</p>
     *
     * @param outTradeNo 我方支付单号
     * @return 是否处理成功
     */
    boolean mockPaySuccess(String outTradeNo);

    // ==================================================================================
    //  二、异步链路（MQ 消费者）—— 必须可靠、必须幂等
    // ==================================================================================

    /**
     * 处理异步出票。
     *
     * <p><b>幂等保证</b>：订单状态 CAS + {@code uk_ticket_no} 唯一索引。</p>
     *
     * @param message 出票消息
     */
    void handleOrderIssue(OrderIssueMessage message);

    /**
     * 处理订单超时关闭。
     *
     * <p><b>幂等保证</b>：订单状态 CAS（{@code WHERE status = 10}）。</p>
     *
     * @param message 超时消息
     */
    void handleOrderTimeout(OrderTimeoutMessage message);

    // ==================================================================================
    //  三、查询链路
    // ==================================================================================

    /**
     * 查询订单详情。
     *
     * @param userId  用户 ID（用于越权校验）
     * @param orderNo 订单号
     * @return 订单 VO
     */
    com.smartreserve.vo.reservation.ReservationOrderVO getOrderDetail(Long userId, String orderNo);

    /**
     * 分页查询「我的预约」。
     *
     * <p>⚠️ {@code userId} 必须来自 JWT，<b>不能</b>从查询参数接收 ——
     * 否则用户改一下参数就能看到别人的订单（水平越权漏洞）。</p>
     *
     * @param userId 用户 ID（来自登录态）
     * @param query  查询条件
     * @return 订单分页结果
     */
    com.smartreserve.common.result.PageResult<com.smartreserve.vo.reservation.ReservationOrderVO>
    pageMyOrders(Long userId, com.smartreserve.dto.reservation.ReservationQueryDTO query);

    // ==================================================================================
    //  四、查询链路（运营端）—— ⚠️ 只能挂在 /api/admin/** 下
    // ==================================================================================

    /**
     * 分页查询订单（<b>运营端</b>，可跨用户查询）。
     *
     * <p><b>⚠️ 与 {@link #pageMyOrders} 的关键区别</b>：
     * 本方法<b>不强制按 {@code userId} 过滤</b> —— 运营就是要看到所有人的订单。
     * 因此它<b>只能挂在 {@code /api/admin/**} 下</b>，由运营端鉴权保护；
     * <b>绝不能暴露给 C 端</b>，否则任何人都能查到别人的订单。</p>
     *
     * @param query 查询条件（status / sessionId / orderNo / userId / 时间范围，均可空）
     * @return 订单分页结果
     */
    com.smartreserve.common.result.PageResult<com.smartreserve.vo.reservation.ReservationOrderVO>
    pageOrdersForAdmin(com.smartreserve.dto.reservation.ReservationQueryDTO query);

    /**
     * 查询订单详情（<b>运营端</b>，不校验归属）。
     *
     * <p>与 {@link #getOrderDetail} 的区别：那个方法会校验「订单是否属于当前用户」，
     * 运营端不需要（也不应该）做这个校验 —— 但要靠 {@code /api/admin/**} 的鉴权兜住。</p>
     *
     * @param orderNo 订单号
     * @return 订单 VO
     */
    com.smartreserve.vo.reservation.ReservationOrderVO getOrderDetailForAdmin(String orderNo);
}
