package com.smartreserve.service;

import com.smartreserve.mq.message.OrderIssueMessage;
import com.smartreserve.mq.message.OrderTimeoutMessage;

/**
 * 预约单服务接口 —— <b>本项目最核心的业务接口</b>
 *
 * <p><b>职责</b>：承载预约主链路的全部业务逻辑：
 * 预扣 → 落库 → 异步出票 → 支付/超时 → 状态流转。</p>
 *
 * <p><b>一、主链路的完整时序（理解这个才能理解方法划分）</b></p>
 * <pre>
 *  【同步链路 · 抢票接口】submitReservation()
 *    ① 限流校验（网关层已完成）
 *    ② 幂等校验：Redis SETNX idem:{userId}:{requestId}
 *    ③ 风控 + 场次状态校验
 *    ④ 限购校验：Redis Lua 原子占用额度
 *    ⑤ 【核心】Redis Lua 原子预扣库存
 *    ⑥ 订单落库（status=0 CREATED）+ 写 Outbox 消息（同一本地事务）
 *    ⑦ 返回 orderNo + 倒计时
 *        ↓ （Outbox 投递线程把消息发到 MQ）
 *
 *  【异步链路 · MQ 消费者】handleOrderIssue()
 *    ① 订单状态 CAS：0 CREATED → 10 PENDING_PAY
 *    ② DB 库存：sold_stock +N（单阶段直接扣减）
 *    ③ 生成票号，写 t_order_ticket
 *    ④ 发送 15 分钟延时消息
 *
 *  【同步链路 · 支付】OrderPaymentService.handlePaymentCallback()
 *    ① 支付流水唯一索引幂等
 *    ② 订单状态 CAS：10/20 → 30 PAID
 *
 *  【异步链路 · MQ 消费者】handleOrderTimeout()
 *    ① 订单状态 CAS：10 → 60 TIMEOUT_CLOSED
 *    ② 回补 Redis + DB 库存
 *    ③ 释放限购额度
 *    ④ 触发候补递补
 * </pre>
 *
 * <p><b>二、为什么方法要按「同步/异步」划分而不是按「功能」划分</b></p>
 * <ul>
 *   <li>同步方法（{@code submitReservation}）的约束是<b>极致快</b>：
 *       只能做内存操作和单次写入，绝不能有复杂计算或多次查库。</li>
 *   <li>异步方法（{@code handleOrderIssue}）的约束是<b>可靠</b>：
 *       可以慢，但必须幂等、必须能重试、失败必须进死信队列。</li>
 *   <li>把两者分开，代码评审时一眼就能判断「这个方法里能不能加一个 DB 查询」。</li>
 * </ul>
 *
 * <p><b>三、⚠️ 幂等是贯穿全链路的强制要求</b></p>
 * <table border="1">
 *   <tr><th>方法</th><th>幂等手段</th><th>为什么需要</th></tr>
 *   <tr><td>{@code submitReservation}</td>
 *       <td>Redis SETNX + {@code uk_request_id}</td>
 *       <td>用户连点、网络重试、脚本重放</td></tr>
 *   <tr><td>{@code handleOrderIssue}</td>
 *       <td>订单状态 CAS + {@code uk_ticket_no}</td>
 *       <td>MQ 至少一次投递，可能重复消费</td></tr>
 *   <tr><td>{@code OrderPaymentService.handlePaymentCallback}</td>
 *       <td>{@code uk_out_trade_no} + 流水状态 CAS</td>
 *       <td>支付渠道会重复推送回调（最多 8 次）</td></tr>
 *   <tr><td>{@code handleOrderTimeout}</td>
 *       <td>订单状态 CAS</td>
 *       <td>延时消息 + 定时兜底可能同时触发</td></tr>
 * </table>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>「同步接口不做重活」是高并发系统的第一原则</b>。
 *       所有能异步化的都异步化，同步链路只保留「必须立刻给用户答复」的部分。</li>
 *   <li><b>状态机的收敛点</b>：所有状态变更都必须经过
 *       {@code OrderStatus.checkTransferTo()} 白名单校验 + SQL 的 CAS 更新，
 *       不允许在别处直接 {@code updateById} 改 status。
 *       <br>① <b>白名单管「方向对不对」</b>（10 → 50 是否合法），
 *       <b>CAS 管「并发对不对」</b>（此刻订单还是 10 吗）；
 *       ② 两者是<b>互补</b>而非重复 —— 只有 CAS 时，
 *       误写的非法流转（如 40 已核销 → 10 待支付）会照样执行成功并产生脏数据。</li>
 * </ul>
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
     * 模拟支付成功（学习项目专用）。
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
