package com.smartreserve.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.smartreserve.common.constant.LuaScriptConstants;
import com.smartreserve.common.constant.MqConstants;
import com.smartreserve.common.constant.RedisKeyConstants;
import com.smartreserve.common.enums.CancelReason;
import com.smartreserve.common.enums.OrderStatus;
import com.smartreserve.common.enums.PayStatus;
import com.smartreserve.common.enums.SessionStatus;
import com.smartreserve.common.enums.StockChangeType;
import com.smartreserve.common.exception.BizException;
import com.smartreserve.common.result.PageResult;
import com.smartreserve.common.result.ResultCode;
import com.smartreserve.common.util.RedisUtil;
import com.smartreserve.config.properties.ReservationProperties;
import com.smartreserve.dto.reservation.ReservationQueryDTO;
import com.smartreserve.entity.OrderTicket;
import com.smartreserve.entity.OutboxMessage;
import com.smartreserve.entity.PaymentRecord;
import com.smartreserve.entity.ReservationOrder;
import com.smartreserve.entity.SessionInfo;
import com.smartreserve.entity.StockFlow;
import com.smartreserve.entity.TicketType;
import com.smartreserve.mapper.OrderTicketMapper;
import com.smartreserve.mapper.OutboxMessageMapper;
import com.smartreserve.mapper.PaymentRecordMapper;
import com.smartreserve.mapper.ReservationOrderMapper;
import com.smartreserve.mapper.StockFlowMapper;
import com.smartreserve.mapper.TicketTypeMapper;
import com.smartreserve.mq.message.OrderIssueMessage;
import com.smartreserve.mq.message.OrderTimeoutMessage;
import com.smartreserve.service.OrderPaymentService;
import com.smartreserve.service.OrderPersistenceService;
import com.smartreserve.service.ReservationOrderService;
import com.smartreserve.service.SessionService;
import com.smartreserve.service.WaitlistService;
import com.smartreserve.vo.reservation.ReservationOrderVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 预约单服务实现 —— <b>本项目最核心的业务实现</b>
 *
 * <p><b>【在业务链路中的位置和作用】</b></p>
 * <pre>
 *  ┌─ 同步链路（目标 RT &lt; 10ms）─────────────────────────────────────────┐
 *  │  submitReservation()                                                │
 *  │    ① 幂等校验      Redis SETNX                                      │
 *  │    ② 场次校验      状态 + 时间（服务端时间）                          │
 *  │    ③ 票种校验      存在 + 上架 + 归属                                 │
 *  │    ④ 限购占用      Redis Lua「校验+占用」                            │
 *  │    ⑤ 库存预扣      Redis Lua「检查+DECRBY」  ← 防超卖的核心            │
 *  │    ⑥ 订单落库 + Outbox  ★ 唯一的 DB 事务边界（OrderPersistenceService）│
 *  │    ⑦ 返回 orderNo + 倒计时                                          │
 *  └─────────────────────────────────────────────────────────────────────┘
 *                              ↓ Outbox 投递线程
 *  ┌─ 异步链路（MQ 消费者，必须幂等）────────────────────────────────────┐
 *  │  handleOrderIssue()                                                 │
 *  │    ① 状态 CAS     0 CREATED → 10 PENDING_PAY  ← 幂等闸门              │
 *  │    ② DB 库存      sold_stock +N（单阶段直接扣减）                    │
 *  │    ③ 生成票券     票号 + 二维码（uk_ticket_no 兜底幂等）              │
 *  │    ④ 写延时消息    15 分钟后触发超时取消                              │
 *  └─────────────────────────────────────────────────────────────────────┘
 *                              ↓ 支付 / 15 分钟超时
 *  ┌─ 支付链路 ──────────────────────────────────────────────────────────┐
 *  │  createPayment()        10 → 20，创建支付流水                        │
 *  │  mockPaySuccess()       模拟渠道回调                                 │
 *  │  └→ OrderPaymentService.handlePaymentCallback()  幂等 → 校验 → 30 PAID│
 *  └─────────────────────────────────────────────────────────────────────┘
 *                              ↓ 15 分钟未支付
 *  ┌─ 超时链路 ──────────────────────────────────────────────────────────┐
 *  │  handleOrderTimeout()                                               │
 *  │    ① 状态 CAS     10 → 60 TIMEOUT_CLOSED  ← 幂等闸门                 │
 *  │    ② 回补库存      Redis Lua + DB 条件更新                           │
 *  │    ③ 释放限购额度  Redis Lua                                        │
 *  │    ④ 触发候补递补  WaitlistService.promoteNext()                    │
 *  └─────────────────────────────────────────────────────────────────────┘
 * </pre>
 *
 * <p><b>【涉及的技术原理】</b></p>
 * <ol>
 *   <li><b>为什么 {@code submitReservation} 不加 {@code @Transactional}</b>：
 *       Redis 操作<b>不参与</b>数据库事务。若把整个方法包在事务里，
 *       会给人「Redis 扣减也会跟着回滚」的错觉 ——
 *       而实际上 Redis 已经扣掉了，事务回滚不会还回去。
 *       <b>明确事务边界（只包住 DB 写入），Redis 侧用补偿兜底</b>，
 *       比虚假的「全局强一致」更安全。</li>
 *
 *   <li><b>CAS（Compare-And-Swap）状态流转</b>：
 *       所有状态变更都走 {@code UPDATE ... WHERE id=? AND status=?}，
 *       用<b>影响行数</b>判断是否抢占成功。
 *       <br>· 影响行数 = 1 → 本次是「第一个」到达的，执行副作用
 *       <br>· 影响行数 = 0 → 已被其他流程处理，<b>直接返回，绝不重复执行副作用</b>
 *       <br>这是「延时消息 + 定时兜底任务」可能同时触发时的幂等保证。</li>
 *
 *   <li><b>为什么用 status 而不是 version 做 CAS 条件</b>：
 *       「状态」本身就是最精确的并发控制条件，语义比版本号清晰。
 *       {@code WHERE status = 10} 一眼看出「只有待支付才能被取消」；
 *       {@code WHERE version = 3} 需要回溯上下文才知道意图。</li>
 * </ol>
 *
 * <p><b>【业务边界处理】</b></p>
 * <table border="1">
 *   <tr><th>边界场景</th><th>处理方式</th></tr>
 *   <tr><td><b>重复预约</b>（用户连点 / 脚本重放）</td>
 *       <td>三层防护：① Redis SETNX 挡住 99%；
 *           ② {@code uk_request_id} 唯一索引物理兜底；
 *           ③ 捕获 {@code DuplicateKeyException} 返回友好提示</td></tr>
 *   <tr><td><b>库存扣到一半失败</b></td>
 *       <td>分三段处理：
 *           <br>· Redis 预扣成功但落库失败 → 立即回滚 Redis 库存 + 释放额度（catch 块）
 *           <br>· 落库成功但出票失败 → 订单置 90 异常 + 告警
 *           <br>· 进程被 kill（catch 块没执行）→ 由「库存对账任务」扫描补偿</td></tr>
 *   <tr><td><b>Redis 不可用</b></td>
 *       <td>⚠️ <b>快速失败</b>，绝不降级为「查 DB 扣减」——
 *           那会在流量洪峰下打垮数据库。
 *           （注意与限流的 fail-open 策略相反，因为这里关系到正确性）</td></tr>
 *   <tr><td><b>支付回调重复</b></td>
 *       <td>{@code uk_out_trade_no} 唯一索引 + 流水状态 CAS 双重幂等</td></tr>
 *   <tr><td><b>支付金额被篡改</b></td>
 *       <td>回调时必须校验「渠道金额 == 订单应付金额」，不一致则拒绝</td></tr>
 *   <tr><td><b>并发取消</b>（用户点击 + 超时任务同时触发）</td>
 *       <td>状态 CAS 保证只有一个能成功，另一个影响行数 0 直接返回，不重复回补</td></tr>
 * </table>
 *
 * <p><b>【并发扩大 10 倍会先出什么问题】</b></p>
 * <ol>
 *   <li><b>最先出问题：Redis 的 Lua 执行队列</b>。
 *       每次抢票要执行 <b>3 次 Lua</b>（限购占用 + 库存预扣 + 失败时的额度释放）。
 *       Redis 执行 Lua 时阻塞整个实例，QPS 扩大 10 倍后
 *       <b>三次 Lua 叠加会打满 Redis 的 CPU</b>，导致所有 Redis 操作变慢，
 *       进而拖慢整个抢票接口。
 *       <b>应对</b>：① 把「限购占用 + 库存预扣」合并成<b>一个 Lua 脚本</b>，
 *       从 3 次往返降到 2 次；② 引入 Redis 集群做读写分离。</li>
 *   <li><b>其次是 {@code t_reservation_order} 的写入</b>。
 *       订单表有 6 个索引，每次 INSERT 维护 6 棵 B+ 树。
 *       QPS 上万后写入成为瓶颈。
 *       <b>应对</b>：① 按 {@code user_id} 分表（表设计时已固定分片键）；
 *       ② 砍掉非必要索引；③ 订单表只留核心字段，明细拆子表。</li>
 *   <li><b>再次是 {@code idx_status_expire} 的扫描压力</b>。
 *       超时兜底任务每 1 分钟扫一次 {@code status=10 AND expire_time < now()}，
 *       待支付订单量扩大 10 倍后这个范围扫描会变慢。
 *       <b>应对</b>：① 提高扫描频率但缩小 LIMIT；
 *       ② 改用 Redis ZSet 存「待超时订单」（score=过期时间），
 *       用 {@code ZRANGEBYSCORE} 精确取到期订单，完全避开 DB 扫描。</li>
 *   <li><b>最后是订单号生成的碰撞概率</b>。
 *       {@code R + yyyyMMddHHmmss + 4位随机} 在同一秒内只有 9000 种组合，
 *       若单秒订单量超过 9000，碰撞概率会显著上升，
 *       表现为「偶发的唯一键冲突导致下单失败」。
 *       <b>应对</b>：改用雪花 ID 转 36 进制，或用 Redis INCR 号段。</li>
 * </ol>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ReservationOrderServiceImpl implements ReservationOrderService {

    private final ReservationOrderMapper reservationOrderMapper;
    private final TicketTypeMapper ticketTypeMapper;
    // 【这个依赖在干嘛】库存流水写入。库存的每一次变更（扣减/回补）都必须留痕，
    //   否则 StockReconcileTask 的「流水净额 == 已售库存」断言永远不成立，
    //   对账会变成「每轮都报假警报」—— 真出问题时反而被淹没。
    private final StockFlowMapper stockFlowMapper;
    private final OrderTicketMapper orderTicketMapper;
    private final PaymentRecordMapper paymentRecordMapper;
    private final OutboxMessageMapper outboxMessageMapper;
    private final SessionService sessionService;
    private final WaitlistService waitlistService;
    private final OrderPersistenceService orderPersistenceService;
    // 【这个依赖在干嘛】支付回调处理。必须通过注入的 Bean 跨类调用（而非同类内部方法），
    //   否则 AOP 代理不在场，@Transactional 会静默失效 —— 详见 OrderPaymentService 类注释。
    private final OrderPaymentService orderPaymentService;
    private final RedisUtil redisUtil;
    private final ReservationProperties reservationProperties;
    private final ObjectMapper objectMapper;

    /**
     * 免费订单的支付单号前缀。
     * <p>免费订单不落支付流水，所以用该前缀作为「已无需渠道支付」的标记，
     * 前端拿到以它开头的 outTradeNo 时不要再调模拟回调接口。</p>
     */
    public static final String FREE_PAYMENT_PREFIX = "FREE_";

    // ==================================================================================
    //  一、同步链路：提交预约（抢票）
    // ==================================================================================

    /**
     * 提交预约（抢票）—— <b>目标 RT &lt; 10ms</b>。
     *
     * <p>⚠️ 本方法内禁止复杂查询、禁止循环查库、禁止同步调用外部服务。</p>
     *
     * @param userId       用户 ID
     * @param sessionId    场次 ID
     * @param ticketTypeId 票种 ID
     * @param quantity     数量
     * @param requestId    幂等号
     * @return 订单号
     */
    @Override
    // 【这个方法在干嘛】抢票主链路 —— 整个项目最核心、也是并发风险最高的一段代码。执行顺序：
    //   ① 幂等拦截（Redis SETNX）→ ② 场次校验（用服务端时间）→ ③ 票种校验 →
    //   ④ 限购占用（Lua 原子「校验+占用」）→ ⑤ 库存预扣（Lua 原子「检查+扣减」）→
    //   ⑥ 订单 + Outbox 同事务落库。前面 3 步在 Redis 上产生副作用，所以失败时必须按步回滚。
    //   ⚠️ 为什么这个方法上【没有】@Transactional：它要在事务前后操作 Redis，事务只应包住第 ⑥ 步（在 OrderPersistenceServiceImpl 里）。
    public String submitReservation(Long userId, Long sessionId, Long ticketTypeId,
                                    Integer quantity, String requestId) {
        long startTime = System.currentTimeMillis();

        // ---------- ① 幂等校验（Redis 快路径） ----------
        String idempotentKey = String.format(RedisKeyConstants.IDEMPOTENT_REQUEST, userId, requestId);
        // 【这行代码在干嘛】幂等「快路径」：用 SETNX 抢占 requestId。
        //   ① 抢不到（返回 false）说明是重复提交 → 直接抛「请勿重复提交」，连场次都不用查；
        //   ② 为什么需要它：用户连点、客户端重试在网络抖动时非常常见，让这些重复请求在 Redis 层就被挡住，根本落不到 DB；
        //   ③ 它只是快路径 —— DB 侧还有 uk_request_id 唯一索引做最后防线（Redis 挂了也不会重复下单）。
        Boolean firstRequest = redisUtil.setIfAbsent(
                idempotentKey, "PROCESSING", RedisKeyConstants.Ttl.IDEMPOTENT);
        if (Boolean.FALSE.equals(firstRequest)) {
            throw new BizException(ResultCode.ORDER_DUPLICATE_SUBMIT);
        }

        boolean quotaOccupied = false;
        boolean stockDeducted = false;

        try {
            // ---------- ② 场次校验（⚠️ 用服务端时间） ----------
            SessionInfo session = sessionService.getSessionEntity(sessionId);
        // 【这行代码在干嘛】校验场次当前是否「可预约」。
    //   ① 三重判断：状态是否为放票中 + 当前时间是否已过开售时间 + 是否未到停售时间；
    //   ② ⚠️ 关键点：时间一律用【服务端时间】（LocalDateTime.now()），不用前端传来的时间 ——
    //      否则用户改本机系统时间就能提前抢票，绕过售卖窗口。
            validateSessionOnSale(session);

            // ---------- ③ 票种校验 ----------
            TicketType ticketType = BizException.notNull(
                    ticketTypeMapper.selectById(ticketTypeId),
                    ResultCode.TICKET_TYPE_NOT_FOUND);
            if (!ticketType.getSessionId().equals(sessionId)) {
                throw new BizException(ResultCode.TICKET_TYPE_NOT_FOUND, "票种与场次不匹配");
            }

            int limit = ticketType.getPerUserLimit() != null
                    ? ticketType.getPerUserLimit()
                    : reservationProperties.getDefaultPerUserLimit();

            // ---------- ④ 限购占用（Redis Lua 原子「校验 + 占用」） ----------
            // 【这行代码在干嘛】占用限购额度（走 Lua 脚本，内部是「读已购数 → 判断超额 → 累加」的原子操作）。
            //   ① 为什么用独立计数表 + Redis 原子脚本，而不是在订单表上加唯一约束：
            //      限购是「业务规则」（今天限 2 张、明天可能限 5 张），随时会变；唯一索引是物理约束，改不动，还会误杀合法的第 2 单。
            //   ② 顺序上它排在库存预扣【之前】：先挡住超额的人，避免白扣一次库存再回滚。
            occupyQuota(userId, sessionId, ticketTypeId, quantity, limit, session.saleTtlSeconds());
            quotaOccupied = true;

            // ---------- ⑤ 库存预扣（Redis Lua 原子「检查 + DECRBY」）—— 防超卖核心 ----------
            String stockKey = String.format(RedisKeyConstants.STOCK_TICKET, sessionId, ticketTypeId);
            Long deductResult = redisUtil.executeLua(
                    LuaScriptConstants.STOCK_DEDUCT_SCRIPT,
                    List.of(stockKey),
                    quantity,
                    session.saleTtlSeconds());

                // 【这个判断在干嘛】Lua 返回 -1 表示「库存 key 不存在」（未预热或已过期）。
                //   ① 处理方式：直接抛 STOCK_NOT_READY 快速失败；
                //   ② ⚠️ 绝对不能降级成「查数据库扣减」—— 那等于把洪峰流量全部导向 MySQL，
                //      数据库会被打垮，这是比「抢不到票」严重得多的故障。宁可失败，不可降级。
            if (deductResult == null || deductResult == -1L) {
                // ⚠️ 库存 Key 不存在（未预热或已过期）→ 快速失败。
                //    绝不能降级为「查 DB 扣减」，那会在流量洪峰下打垮数据库
                throw new BizException(ResultCode.STOCK_NOT_READY);
            }
            if (deductResult == -2L) {
                throw new BizException(ResultCode.ORDER_QUANTITY_ILLEGAL);
            }
                // 【这个判断在干嘛】Lua 返回 0 表示库存不足（票已售罄）。
                //   ① 抛 STOCK_NOT_ENOUGH → 前端展示「库存不足，手慢了」；
                //   ② 注意此时【没有】扣到库存（脚本判断后未执行 DECRBY），所以下面补偿时只回滚限购额度、不回补库存；
                //      这个区分很重要 —— 多回补一次就会产生「幽灵库存」。
            if (deductResult == 0L) {
                throw new BizException(ResultCode.STOCK_NOT_ENOUGH);
            }
            stockDeducted = true;

            // ---------- ⑥ 订单落库 + Outbox 写入（唯一的 DB 事务边界） ----------
            String traceId = MDC.get(com.smartreserve.common.constant.BizConstants.MDC_TRACE_ID);
            // 【这行代码在干嘛】把订单和出票消息写进数据库 —— 整条链路【唯一的事务边界】。
            //   ① 为什么单独抽一个类来做：@Transactional 靠 AOP 代理生效，同类内部 this.xxx() 调用会绕过代理，
            //      事务会静默失效（不报错、不告警，只在"写失败没回滚"时才暴露）；
            //   ② 为什么订单和 Outbox 消息必须同事务：否则会留下「有订单但永远不会出票」的孤儿数据。
            ReservationOrder order = orderPersistenceService.saveOrderWithIssueMessage(
                    userId, session, ticketType, quantity, requestId, traceId);

            long cost = System.currentTimeMillis() - startTime;
            log.info("[抢票成功] orderNo={}, userId={}, sessionId={}, ticketTypeId={}, quantity={}, cost={}ms",
                    order.getOrderNo(), userId, sessionId, ticketTypeId, quantity, cost);
            return order.getOrderNo();

        } catch (BizException e) {
            // 业务异常：回滚 Redis 副作用 + 清理幂等标记，允许用户修正后重试
            compensateOnFailure(stockDeducted, quotaOccupied,
                    userId, sessionId, ticketTypeId, quantity, requestId, idempotentKey);
            throw e;
        } catch (Exception e) {
            // 系统异常：同样回滚
            compensateOnFailure(stockDeducted, quotaOccupied,
                    userId, sessionId, ticketTypeId, quantity, requestId, idempotentKey);
            log.error("[抢票异常] userId={}, sessionId={}, ticketTypeId={}", userId, sessionId, ticketTypeId, e);
            throw new BizException(ResultCode.INTERNAL_SERVER_ERROR, "系统繁忙，请稍后重试", e);
        }
    }

    /**
     * 取消预约（用户主动取消未支付订单）。
     *
     * @param userId  用户 ID
     * @param orderNo 订单号
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void cancelReservation(Long userId, String orderNo) {
        ReservationOrder order = loadOrderByNo(orderNo);

        if (!order.getUserId().equals(userId)) {
            throw new BizException(ResultCode.ORDER_NOT_BELONG_TO_USER);
        }
        if (!order.cancellable()) {
            throw new BizException(ResultCode.ORDER_CANNOT_CANCEL,
                    "当前状态（" + order.status().getDesc() + "）不可取消");
        }

        // ---------- ① 白名单校验 + 状态 CAS（幂等闸门）----------
        // 【为什么两步都要】白名单管「方向对不对」（10 → 50 是否合法），
        //   CAS 管「并发对不对」（此刻订单还是 10 吗）。缺任何一个都有漏洞：
        //   只有 CAS 时，若某处误写成非法流转（如 40 已核销 → 10 待支付），SQL 照样执行成功。
        OrderStatus.PENDING_PAY.checkTransferTo(OrderStatus.CANCELLED);
        int rows = reservationOrderMapper.updateStatusWithCancelCas(
                order.getId(),
                OrderStatus.PENDING_PAY.getCode(),
                OrderStatus.CANCELLED.getCode(),
                CancelReason.USER_CANCEL.getCode());
        if (rows == 0) {
            log.warn("[取消预约] CAS 失败，订单状态已变更: orderNo={}", orderNo);
            return;
        }

        // ---------- ② 回补库存 + 释放额度 ----------
        rollbackStockInternal(order.getSessionId(), order.getTicketTypeId(),
                order.getQuantity(), orderNo);
        releaseQuota(order.getUserId(), order.getSessionId(),
                order.getTicketTypeId(), order.getQuantity());

        // ---------- ③ 触发候补递补 ----------
        // ⚠️ 这一步容易遗漏：库存回补后若有候补用户，
        //    名额应立刻给他们，而不是留在池子里等下一次抢票
        promoteWaitlistIfNeeded(order.getSessionId(), order.getTicketTypeId(), order.getQuantity());

        log.info("[取消预约] orderNo={}, userId={}, quantity={}", orderNo, userId, order.getQuantity());
    }

    // ==================================================================================
    //  二、支付链路
    // ==================================================================================

    /**
     * 发起支付。
     *
     * @param userId  用户 ID
     * @param orderNo 订单号
     * @param channel 支付渠道
     * @return 我方支付单号
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public String createPayment(Long userId, String orderNo, Integer channel) {
        ReservationOrder order = loadOrderByNo(orderNo);

        if (!order.getUserId().equals(userId)) {
            throw new BizException(ResultCode.ORDER_NOT_BELONG_TO_USER);
        }
        if (order.isExpired()) {
            throw new BizException(ResultCode.ORDER_EXPIRED);
        }

        // 状态机白名单校验：只有「待支付」才能发起支付
        OrderStatus current = order.status();
        // 【这行代码在干嘛】状态机「白名单」校验：只有「待支付(10)」才允许流转到「支付中(20)」。
    //   ① 白名单是「只列允许的」，没列的一律拒绝 —— 比黑名单安全：新增状态时忘了配置会直接拒绝，而不是静默放行。
    //   ② 校验通过后紧接着还要做 CAS 更新（下面那行），因为"校验"和"更新"之间可能被并发插入，
    //      只有 UPDATE ... WHERE status=旧值 才能真正保证「这段逻辑只有一个线程执行成功」。
        current.checkTransferTo(OrderStatus.PAYING);

        // CAS：10 待支付 → 20 支付中
        int rows = reservationOrderMapper.updateStatusCas(
                order.getId(), OrderStatus.PENDING_PAY.getCode(), OrderStatus.PAYING.getCode());
        if (rows == 0) {
            throw new BizException(ResultCode.ORDER_STATUS_ILLEGAL, "订单状态已变更，请刷新后重试");
        }

        // ---------- 创建支付流水 ----------
        // ⚠️ 免费订单（金额 0）不走支付渠道，直接置为已支付
        if (order.isFree()) {
            // ⚠️ 修复（2026-09-17 联调实测发现）：
            //    原实现只把状态推到 20（支付中）就 return，但既没有支付流水、
            //    也不会走任何回调，导致**免费订单永久卡在「支付中」**——
            //    既不能再支付（payable 只认 10），也不能取消（cancellable 只认 10），
            //    用户永远拿不到可用票券。这与本行注释声明的「直接置为已支付」不一致。
            //    修复方式：在 10→20 的 CAS 之后，直接复用支付回调的 CAS（条件 status IN (10,20)，
            //    见 ReservationOrderMapper.updateStatusForPaidCas），把订单推到 30 已支付。
            // 白名单校验：上面刚完成 10 → 20 的 CAS，此处源状态确定为「支付中」
            OrderStatus.PAYING.checkTransferTo(OrderStatus.PAID);
            int paidRows = reservationOrderMapper.updateStatusForPaidCas(
                    order.getId(), OrderStatus.PAID.getCode(), LocalDateTime.now());
            if (paidRows == 0) {
                throw new BizException(ResultCode.ORDER_STATUS_ILLEGAL, "订单状态已变更，请刷新后重试");
            }
            log.info("[发起支付] 免费订单，已直接置为已支付: orderNo={}", orderNo);
            return FREE_PAYMENT_PREFIX + orderNo;
        }

        String outTradeNo = generateOutTradeNo(orderNo);
        PaymentRecord record = new PaymentRecord();
        record.setOutTradeNo(outTradeNo);
        record.setOrderNo(orderNo);
        record.setChannel(channel == null ? 3 : channel);
        record.setAmountCent(order.payableAmountCent());
        record.setStatus(PayStatus.PENDING.getCode());
        paymentRecordMapper.insert(record);

        log.info("[发起支付] orderNo={}, outTradeNo={}, channel={}, amountCent={}",
                orderNo, outTradeNo, record.getChannel(), record.getAmountCent());
        return outTradeNo;
    }

    /**
     * <b>模拟支付成功</b>（学习项目专用）。
     *
     * <p><b>【为什么需要它】</b>：真实支付需要商户资质与回调地址，
     * 学习项目无法对接。但「支付回调」这条链路涉及
     * <b>幂等、金额校验、状态流转</b>三个核心技术点，
     * 用一个模拟接口走完全相同的代码路径，
     * <b>技术价值与真实对接完全等价</b>。</p>
     *
     * <p><b>【⚠️ 生产环境必须关闭】</b>：
     * {@code biz.reservation.mock-payment-enabled=false}。
     * 否则任何人都能调用它「免费」把订单改成已支付。</p>
     *
     * @param outTradeNo 我方支付单号
     * @return 是否处理成功
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public boolean mockPaySuccess(String outTradeNo) {
        if (!Boolean.TRUE.equals(reservationProperties.getMockPaymentEnabled())) {
            throw new BizException(ResultCode.FORBIDDEN, "模拟支付已关闭");
        }

        PaymentRecord record = paymentRecordMapper.selectByOutTradeNo(outTradeNo);
        if (record == null) {
            throw new BizException(ResultCode.PAYMENT_NOT_FOUND);
        }

        // 复用真实回调的处理逻辑 —— 保证两条路径的代码完全一致
        // 【为什么是跨类调用】同类内部调用（this.xxx()）会绕过 AOP 代理，
        //   使 @Transactional 静默失效。因此 handlePaymentCallback 被抽到
        //   独立的 OrderPaymentService 中，这里通过注入的 Bean 调用（详见该类注释）。
        orderPaymentService.handlePaymentCallback(outTradeNo,
                "MOCK_" + System.currentTimeMillis(),
                record.getAmountCent(),
                "{\"mock\":true,\"outTradeNo\":\"" + outTradeNo + "\"}");
        return true;
    }

    // ==================================================================================
    //  三、异步链路：出票与超时
    // ==================================================================================

    /**
     * 处理异步出票。
     *
     * <p><b>幂等保证</b>：订单状态 CAS + {@code uk_ticket_no} 唯一索引。</p>
     *
     * @param message 出票消息
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    // 【这个方法在干嘛】异步出票：把订单从「已受理(0)」推进到「待支付(10)」，并生成票券。
    //   ① 它是 MQ 消费者调用的（本地无 MQ 时由 OutboxDeliveryTask 直接调用兜底）；
    //   ② 幂等靠「状态 CAS（0→10）+ 票券 uk_ticket_no 唯一索引」双重保证：MQ 重复投递不会重复出票；
    //   ③ 出票时才做两件事：扣数据库 sold_stock（DB 条件更新是防超卖第二层），以及计算 15 分钟后过期时间。
    public void handleOrderIssue(OrderIssueMessage message) {
        // ---------- ① 白名单校验 + 订单状态 CAS：0 CREATED → 10 PENDING_PAY（幂等闸门） ----------
        OrderStatus.CREATED.checkTransferTo(OrderStatus.PENDING_PAY);
        int rows = reservationOrderMapper.updateStatusCas(
                message.getOrderId(),
                OrderStatus.CREATED.getCode(),
                OrderStatus.PENDING_PAY.getCode());
        if (rows == 0) {
            log.warn("[出票] CAS 失败，订单状态已变更，跳过: orderNo={}", message.getOrderNo());
            return;
        }

        // ---------- ② DB 库存扣减（异步执行，不在同步热点路径上） ----------
        // ⚠️ 这里直接扣 sold_stock（而非走「先 locked_stock++，出票时 locked→sold」），
        //    是一个【刻意的设计取舍】：
        //
        //   方案A（两阶段：先 locked_stock++，出票时 locked→sold）：
        //     · 优点：locked_stock 能精确反映「Redis 已扣但 DB 未出票」的在途量，便于对账
        //     · ❌ 致命缺点：locked_stock++ 必须在【同步抢票路径】执行，
        //        而那是票种表的【热点行】。每次抢票都要 UPDATE 同一行 →
        //        行锁竞争 → 抢票接口 RT 从 5ms 涨到几十毫秒 →
        //        【完全抵消了 Redis 预扣「避免碰热点行」的设计初衷】
        //
        //   方案B（本项目：直接扣 sold_stock）：
        //     · 优点：DB 写入全部在【异步出票】阶段完成，
        //        同步路径只碰 Redis，行锁竞争被转移到异步侧（可容忍）
        //     · 代价：locked_stock 恒为 0，失去了「在途量」这个观测指标
        //
        //   本项目选 B。因为「抢票接口 RT」是高并发系统的第一优先级。
        //   ⚠️「失去在途量观测」的补偿（2026-10-05 补齐）：
        //     StockReconcileTask 改为扫描「长时间停留在 0 已受理」的订单来发现出票堆积。
        //     这比 locked_stock 更直接 —— locked_stock 只能给出一个数量，
        //     而堆积订单能给出 orderNo / 用户 / 场次，直接指向要排查的对象。
        //
        // ⚠️ 条件 total_stock - sold_stock - locked_stock >= qty 仍然保留：
        //    它是「DB 侧防超卖的最后一道防线」——
        //    若 Redis 与 DB 出现不一致（如 Redis 数据丢失后重建），
        //    这条 SQL 能保证 DB 不会被扣成负数。
        int stockRows = ticketTypeMapper.deductStock(
                message.getTicketTypeId(), message.getQuantity());
        if (stockRows == 0) {
            // 数据不一致 → 置为异常订单，等待人工介入（不能静默失败）
            log.error("[出票] DB 库存不足，Redis 与 DB 可能不一致: orderNo={}, ticketTypeId={}, quantity={}",
                    message.getOrderNo(), message.getTicketTypeId(), message.getQuantity());
            // 白名单校验：出票中途失败 → 转入异常，等待人工介入
            OrderStatus.PENDING_PAY.checkTransferTo(OrderStatus.EXCEPTION);
            reservationOrderMapper.updateStatusCas(
                    message.getOrderId(),
                    OrderStatus.PENDING_PAY.getCode(),
                    OrderStatus.EXCEPTION.getCode());
            throw new BizException(ResultCode.STOCK_NOT_READY, "库存确认失败，订单转入异常处理");
        }

        // ---------- ②.5 写库存流水（对账依据） ----------
        // 【这段代码在干嘛】记录「DB 库存扣了多少」到 t_stock_flow。
        //   ① 为什么必须写：StockReconcileTask 的断言是
        //      「SUM(change_type=3) - SUM(change_type=4) == sold_stock」，
        //      不写流水这个等式永远不成立 → 对账退化成「每轮都报假警报」，真问题反被淹没；
        //   ② 为什么放在这个位置：必须在 deductStock 成功之后、且与它在同一个事务里
        //      （本方法已有 @Transactional），否则会出现「库存变了但没记录」的审计盲区。
        recordStockFlow(message.getOrderNo(), message.getSessionId(), message.getTicketTypeId(),
                StockChangeType.DB_DEDUCT, message.getQuantity(), "出票扣减");

        // ---------- ③ 生成票券（票号 + 二维码） ----------
        generateTickets(message);

        // ---------- ④ 更新订单支付截止时间 ----------
        LocalDateTime expireTime = LocalDateTime.now()
                .plusMinutes(reservationProperties.getPayTimeoutMinutes());
        ReservationOrder update = new ReservationOrder();
        update.setId(message.getOrderId());
        update.setExpireTime(expireTime);
        reservationOrderMapper.updateById(update);

        // ---------- ⑤ 写 Outbox：15 分钟延时消息 ----------
        saveTimeoutOutboxMessage(message, expireTime);

        log.info("[出票完成] orderNo={}, quantity={}, expireTime={}",
                message.getOrderNo(), message.getQuantity(), expireTime);
    }

    /**
     * 处理订单超时关闭。
     *
     * <p><b>幂等保证</b>：订单状态 CAS（{@code WHERE status = 10}）。
     * 延时消息与定时兜底任务可能同时触发，CAS 保证副作用只执行一次。</p>
     *
     * @param message 超时消息
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void handleOrderTimeout(OrderTimeoutMessage message) {
        // ---------- ① 白名单校验 + 状态 CAS：10 PENDING_PAY → 60 TIMEOUT_CLOSED（幂等闸门） ----------
        OrderStatus.PENDING_PAY.checkTransferTo(OrderStatus.TIMEOUT_CLOSED);
        int rows = reservationOrderMapper.updateStatusWithCancelCas(
                message.getOrderId(),
                OrderStatus.PENDING_PAY.getCode(),
                OrderStatus.TIMEOUT_CLOSED.getCode(),
                CancelReason.TIMEOUT.getCode());
        if (rows == 0) {
            // 已被用户主动取消或已支付 —— 都属于正常情况，直接返回
            log.info("[超时关闭] CAS 失败，订单已流转，跳过: orderNo={}", message.getOrderNo());
            return;
        }

        // ---------- ② 回补库存（Redis + DB） ----------
        rollbackStockInternal(message.getSessionId(), message.getTicketTypeId(),
                message.getQuantity(), message.getOrderNo());

        // ---------- ③ 释放限购额度 ----------
        releaseQuota(message.getUserId(), message.getSessionId(),
                message.getTicketTypeId(), message.getQuantity());

        // ---------- ④ 触发候补递补 ----------
        promoteWaitlistIfNeeded(message.getSessionId(), message.getTicketTypeId(), message.getQuantity());

        log.info("[超时关闭完成] orderNo={}, quantity={}, source={}",
                message.getOrderNo(), message.getQuantity(), message.getSource());
    }

    // ==================================================================================
    //  四、查询链路
    // ==================================================================================

    /**
     * 查询订单详情。
     *
     * @param userId  用户 ID（用于越权校验）
     * @param orderNo 订单号
     * @return 订单 VO
     */
    @Override
    @Transactional(readOnly = true)
    public ReservationOrderVO getOrderDetail(Long userId, String orderNo) {
        ReservationOrder order = loadOrderByNo(orderNo);

        // ⚠️ 越权校验：C 端用户只能查自己的订单。
        //    缺这一步的话，用户改一下 orderNo 就能看到别人的订单（水平越权）
        if (userId != null && !order.getUserId().equals(userId)) {
            throw new BizException(ResultCode.ORDER_NOT_BELONG_TO_USER);
        }

        ReservationOrderVO vo = ReservationOrderVO.from(order);
        // 补充场次标题（跨表数据，由 Service 层组装）
        SessionInfo session = sessionService.getSessionEntity(order.getSessionId());
        vo.setSessionTitle(session.getTitle());
        return vo;
    }

    /**
     * 分页查询「我的预约」。
     *
     * @param userId  用户 ID
     * @param query   查询条件
     * @return 订单分页结果
     */
    @Override
    @Transactional(readOnly = true)
    public PageResult<ReservationOrderVO> pageMyOrders(Long userId, ReservationQueryDTO query) {
        Page<ReservationOrder> page = new Page<>(query.safeCurrent(), query.safeSize());

        Page<ReservationOrder> result = reservationOrderMapper.selectPage(page,
                Wrappers.<ReservationOrder>lambdaQuery()
                        // ⚠️ userId 来自 JWT，不是前端传的 —— 防水平越权
                        .eq(ReservationOrder::getUserId, userId)
                        // 条件开关：status 为 null 时不拼该条件
                        .eq(query.getStatus() != null, ReservationOrder::getStatus, query.getStatus())
                        .eq(query.getSessionId() != null, ReservationOrder::getSessionId, query.getSessionId())
                        .orderByDesc(ReservationOrder::getCreateTime));

        return PageResult.of(result, ReservationOrderVO::from);
    }

    /**
     * 分页查询订单（<b>运营端</b>，可跨用户）。
     *
     * <p><b>⚠️ 与 {@link #pageMyOrders} 的核心区别</b>：本方法<b>不强制按 userId 过滤</b>。
     * 这是运营端的正当需求（要看到所有人的订单），但也是<b>最大的越权风险点</b> ——
     * 所以它只能挂在 {@code /api/admin/**} 下，由运营端鉴权（{@code userType=2}）保护。</p>
     *
     * <p>比 C 端多支持三个筛选：{@code orderNo}（精确）、{@code userId}（按人查）、
     * 创建时间范围（左闭右开）。</p>
     *
     * @param query 查询条件（均可空）
     * @return 订单分页结果
     */
    @Override
    @Transactional(readOnly = true)
    public PageResult<ReservationOrderVO> pageOrdersForAdmin(ReservationQueryDTO query) {
        Page<ReservationOrder> page = new Page<>(query.safeCurrent(), query.safeSize());

        Page<ReservationOrder> result = reservationOrderMapper.selectPage(page,
                Wrappers.<ReservationOrder>lambdaQuery()
                        // ⚠️ 这里【刻意不】按 userId 强制过滤 —— 运营要看所有人的订单。
                        //    权限边界靠 URL 前缀 /api/admin/** 的鉴权保证，而不是靠这个条件。
                        .eq(query.getStatus() != null, ReservationOrder::getStatus, query.getStatus())
                        .eq(query.getSessionId() != null, ReservationOrder::getSessionId, query.getSessionId())
                        // 订单号精确匹配（C 端不支持，运营按单号找单是高频操作）
                        .eq(query.getOrderNo() != null && !query.getOrderNo().isBlank(),
                                ReservationOrder::getOrderNo, query.getOrderNo())
                        // 按用户查订单（C 端绝不允许，运营端用于客服场景）
                        .eq(query.getUserId() != null, ReservationOrder::getUserId, query.getUserId())
                        // 创建时间范围：左闭右开，避免「同一条记录被两个区间重复统计」
                        .ge(query.getStartTime() != null, ReservationOrder::getCreateTime, query.getStartTime())
                        .lt(query.getEndTime() != null, ReservationOrder::getCreateTime, query.getEndTime())
                        .orderByDesc(ReservationOrder::getCreateTime));

        return PageResult.of(result, ReservationOrderVO::from);
    }

    /**
     * 查询订单详情（<b>运营端</b>，不校验归属）。
     *
     * @param orderNo 订单号
     * @return 订单 VO
     */
    @Override
    @Transactional(readOnly = true)
    public ReservationOrderVO getOrderDetailForAdmin(String orderNo) {
        // ⚠️ 与 getOrderDetail 的区别：这里【不做】越权校验 —— 运营本来就要查别人的单。
        //    风险由 /api/admin/** 的鉴权兜住（见接口注释）。
        ReservationOrder order = loadOrderByNo(orderNo);

        ReservationOrderVO vo = ReservationOrderVO.from(order);
        // 补充场次标题（跨表数据，由 Service 层组装）
        SessionInfo session = sessionService.getSessionEntity(order.getSessionId());
        vo.setSessionTitle(session.getTitle());
        return vo;
    }

    // ==================================================================================
    //  私有辅助方法
    // ==================================================================================

    /**
     * 失败补偿：回滚 Redis 侧的副作用。
     *
     * <p><b>⚠️ 补偿顺序必须与执行顺序相反（栈式回滚）</b>：
     * 先扣库存再占额度 → 回滚时先释放额度再回补库存。
     * 顺序反了会导致中间态被其他请求观察到（虽然影响很小，但不符合原则）。</p>
     *
     * @param stockDeducted  库存是否已预扣
     * @param quotaOccupied  额度是否已占用
     * @param userId         用户 ID
     * @param sessionId      场次 ID
     * @param ticketTypeId   票种 ID
     * @param quantity       数量
     * @param requestId      幂等号
     * @param idempotentKey  幂等 Key
     */
    // 【这个方法在干嘛】抢票失败后的补偿：把已经产生的 Redis 副作用按【相反顺序】回滚。
    //   ① 顺序是栈式的：先扣库存再占额度 → 回滚时先释放额度再回补库存；顺序反了会让中间态被其他请求观察到；
    //   ② 只回滚「确实做过」的那几步（用 stockDeducted / quotaOccupied 两个布尔标记判断）；
    //   ③ 补偿本身失败不能掩盖原始异常 —— 只记 ERROR 日志，交给库存对账任务兜底修复；
    //   ④ 最后一定要删掉幂等键，否则用户改成正确的参数重试时，会被自己的幂等键拦住。
    private void compensateOnFailure(boolean stockDeducted, boolean quotaOccupied,
                                     Long userId, Long sessionId, Long ticketTypeId,
                                     Integer quantity, String requestId, String idempotentKey) {
        try {
            if (stockDeducted) {
                rollbackStockInternal(sessionId, ticketTypeId, quantity, "COMPENSATE:" + requestId);
            }
            if (quotaOccupied) {
                releaseQuota(userId, sessionId, ticketTypeId, quantity);
            }
        } catch (Exception e) {
            // ⚠️ 补偿失败不能掩盖原始异常 —— 只记日志，由对账任务兜底修复
            log.error("[抢票补偿] Redis 回滚失败，等待对账任务修复: userId={}, sessionId={}, ticketTypeId={}",
                    userId, sessionId, ticketTypeId, e);
        }
        // 清理幂等标记，允许用户修正参数后重试
        try {
            redisUtil.delete(idempotentKey);
        } catch (Exception e) {
            log.warn("[抢票补偿] 幂等标记清理失败: key={}", idempotentKey, e);
        }
    }

    /**
     * 校验场次是否处于可预约状态。
     *
     * <p>⚠️ 时间校验一律使用<b>服务端时间</b>。前端倒计时仅作展示，
     * 用户改本地系统时间不影响校验结果。</p>
     *
     * @param session 场次实体
     */
    private void validateSessionOnSale(SessionInfo session) {
        if (!SessionStatus.of(session.getStatus()).canReserve()) {
            throw new BizException(ResultCode.SESSION_NOT_ON_SALE);
        }
        LocalDateTime now = LocalDateTime.now();
        if (session.getSaleStartTime() != null && now.isBefore(session.getSaleStartTime())) {
            throw new BizException(ResultCode.SESSION_SALE_NOT_STARTED);
        }
        if (session.getSaleEndTime() != null && now.isAfter(session.getSaleEndTime())) {
            throw new BizException(ResultCode.SESSION_SALE_ENDED);
        }
    }

    /**
     * 占用限购额度（Redis Lua 原子「校验 + 占用」）。
     *
     * <p><b>⚠️ {@code ttlSeconds} 必须由场次动态算出（{@link SessionInfo#saleTtlSeconds()}），
     * 不能用固定常量</b>：限购键是<b>首次下单时创建</b>的，Lua 脚本只在
     * {@code TTL < 0}（即首次创建）时设置过期时间 —— 所以传进来的值就是它的最终寿命。
     * 曾经写死 48 小时，而实测存在 441 小时的合法售卖窗口，
     * 导致长窗口场次的限购在售卖中途失效（用户可再买一轮）。</p>
     *
     * @param userId       用户 ID
     * @param sessionId    场次 ID
     * @param ticketTypeId 票种 ID
     * @param quantity     数量
     * @param limit        限购上限
     * @param ttlSeconds   限购键的 TTL（秒），由 {@link SessionInfo#saleTtlSeconds()} 计算
     */
    private void occupyQuota(Long userId, Long sessionId, Long ticketTypeId,
                             int quantity, int limit, long ttlSeconds) {
        String quotaKey = String.format(RedisKeyConstants.QUOTA_USER_SESSION, sessionId, userId);
        Long result = redisUtil.executeLua(
                LuaScriptConstants.QUOTA_CHECK_AND_OCCUPY_SCRIPT,
                List.of(quotaKey),
                String.valueOf(ticketTypeId),
                quantity,
                limit,
                ttlSeconds);

        if (result == null || result == -1L) {
            throw new BizException(ResultCode.ORDER_QUANTITY_ILLEGAL);
        }
        if (result == 0L) {
            throw new BizException(ResultCode.ORDER_PER_USER_LIMIT_EXCEEDED,
                    String.format("本场次每人最多预约 %d 张", limit));
        }
    }

    /**
     * 释放限购额度（Redis Lua）。
     *
     * <p>⚠️ 参数用包装类 {@code Integer}：数量可能为 null（历史脏数据），
     * 用基本类型 {@code int} 会在自动拆箱时抛 {@code NullPointerException}。</p>
     *
     * @param userId       用户 ID
     * @param sessionId    场次 ID
     * @param ticketTypeId 票种 ID
     * @param quantity     数量
     */
    private void releaseQuota(Long userId, Long sessionId, Long ticketTypeId, Integer quantity) {
        if (quantity == null || quantity <= 0) {
            return;
        }
        String quotaKey = String.format(RedisKeyConstants.QUOTA_USER_SESSION, sessionId, userId);
        try {
            redisUtil.executeLua(
                    LuaScriptConstants.QUOTA_RELEASE_SCRIPT,
                    List.of(quotaKey),
                    String.valueOf(ticketTypeId),
                    quantity);
        } catch (Exception e) {
            // ⚠️ Redis 释放失败不应中断主流程（订单已关闭是更重要的状态变更），
            //    由对账任务修复额度计数
            log.error("[释放限购额度] Redis 操作失败，等待对账任务修复: userId={}, sessionId={}",
                    userId, sessionId, e);
        }
    }

    /**
     * 回补库存（Redis + DB）。
     *
     * <p><b>⚠️ 两层都要有「上限保护」，否则重复回补会产生幽灵库存</b>：
     * Redis 侧用 Lua 的 {@code currentStock >= maxStock} 判断，
     * DB 侧用 {@code WHERE sold_stock >= qty} 判断。</p>
     *
     * @param sessionId    场次 ID
     * @param ticketTypeId 票种 ID
     * @param quantity     数量
     * @param bizNo        业务单号（日志与流水用）
     */
    private void rollbackStockInternal(Long sessionId, Long ticketTypeId, Integer quantity, String bizNo) {
        if (quantity == null || quantity <= 0) {
            return;
        }

        // ---------- Redis 回补 ----------
        TicketType ticketType = ticketTypeMapper.selectById(ticketTypeId);
        int maxStock = (ticketType == null || ticketType.getTotalStock() == null)
                ? 0 : ticketType.getTotalStock();
        String stockKey = String.format(RedisKeyConstants.STOCK_TICKET, sessionId, ticketTypeId);
        try {
            Long result = redisUtil.executeLua(
                    LuaScriptConstants.STOCK_ROLLBACK_SCRIPT,
                    List.of(stockKey),
                    quantity,
                    maxStock,
                    // 纯兜底：脚本会还原 Key 原有的 TTL，只在原本没有 TTL 时才用这个值
                    RedisKeyConstants.Ttl.SESSION_SCOPE_FALLBACK);
            if (result != null && result == -1L) {
                log.warn("[库存回补] Redis 已达上限，疑似重复回补: bizNo={}, ticketTypeId={}",
                        bizNo, ticketTypeId);
            }
        } catch (Exception e) {
            log.error("[库存回补] Redis 操作失败: bizNo={}, ticketTypeId={}", bizNo, ticketTypeId, e);
        }

        // ---------- DB 回补 ----------
        // ⚠️ 条件更新 WHERE sold_stock >= qty 防止回补成负数
        int rows = ticketTypeMapper.rollbackStock(ticketTypeId, quantity);
        if (rows == 0) {
            log.warn("[库存回补] DB 回补未生效（可能已回补过）: bizNo={}, ticketTypeId={}",
                    bizNo, ticketTypeId);
        } else {
            // 【这段代码在干嘛】只有「真正回补成功」才写流水，与上面的幂等保护保持一致。
            //   ⚠️ 若无条件写，重复回补会多记一笔 type=4，
            //      导致「流水净额」比 sold_stock 少 → 对账反而报出反向差异。
            //      流水必须精确镜像真实发生的库存变更，不能多记也不能少记。
            recordStockFlow(bizNo, sessionId, ticketTypeId,
                    StockChangeType.DB_ROLLBACK, quantity, "库存回补");
        }
    }

    /**
     * 写一条库存流水（DB 侧）。
     *
     * <p><b>为什么必须有这个方法</b>：{@code StockReconcileTask} 的对账断言是
     * {@code SUM(change_type=3) - SUM(change_type=4) == t_ticket_type.sold_stock}。
     * 库存变更若不写流水，该等式永远不成立，对账会退化成「每轮都报假警报」——
     * 真正的超卖 / 幽灵库存反而被淹没在噪音里。</p>
     *
     * <p><b>为什么必须与库存变更同事务</b>：否则会出现「库存变了但没记录」的审计盲区，
     * 而对账正是靠流水来证明库存没有被改错的。</p>
     *
     * <p>⚠️ 只记录 DB 侧动作（3 扣减 / 4 回补）。Redis 侧的预扣/释放发生在
     * 抢票同步热点路径上，在那里写 DB 流水会抵消「Redis 预扣避免碰 DB 热点」的设计初衷。</p>
     *
     * @param bizNo        业务单号（订单号）
     * @param sessionId    场次 ID
     * @param ticketTypeId 票种 ID
     * @param changeType   变更类型（只应传 {@link StockChangeType#DB_DEDUCT} 或 {@link StockChangeType#DB_ROLLBACK}）
     * @param changeNum    变更数量（正数）
     * @param remark       备注，便于人工排查
     */
    private void recordStockFlow(String bizNo, Long sessionId, Long ticketTypeId,
                                 StockChangeType changeType, int changeNum, String remark) {
        StockFlow flow = new StockFlow();
        flow.setBizNo(bizNo);
        flow.setSessionId(sessionId);
        flow.setTicketTypeId(ticketTypeId);
        flow.setChangeType(changeType.getCode());
        flow.setChangeNum(changeNum);
        flow.setRemark(remark);
        stockFlowMapper.insert(flow);
    }

    /**
     * 触发候补递补（若队列非空则递补一位）。
     *
     * <p>⚠️ 递补动作被 try-catch 包住：
     * 递补失败不应该影响「订单超时关闭」这个更重要的状态变更。</p>
     *
     * @param sessionId    场次 ID
     * @param ticketTypeId 票种 ID
     * @param quantity     释放的名额数
     */
    private void promoteWaitlistIfNeeded(Long sessionId, Long ticketTypeId, int quantity) {
        try {
            Long promotedUserId = waitlistService.promoteNext(sessionId, ticketTypeId, quantity);
            if (promotedUserId != null) {
                log.info("[候补递补] 已递补用户: userId={}, sessionId={}, ticketTypeId={}",
                        promotedUserId, sessionId, ticketTypeId);
                // TODO(W2): 推送站内信 / 短信通知用户「候补成功，请在 5 分钟内支付」
            }
        } catch (Exception e) {
            log.error("[候补递补] 执行失败，不影响订单关闭: sessionId={}, ticketTypeId={}",
                    sessionId, ticketTypeId, e);
        }
    }

    /**
     * 生成票券。
     *
     * <p><b>⚠️ 幂等靠 {@code uk_ticket_no} 唯一索引</b>：
     * MQ 重复消费时，第二次插入会因唯一键冲突失败 ——
     * 捕获该异常并忽略即可，比「先查再插」可靠得多
     * （后者在并发下两个线程可能都查到「不存在」）。</p>
     *
     * @param message 出票消息
     */
    private void generateTickets(OrderIssueMessage message) {
        for (int i = 0; i < message.getQuantity(); i++) {
            OrderTicket ticket = new OrderTicket();
            ticket.setOrderId(message.getOrderId());
            ticket.setOrderNo(message.getOrderNo());
            ticket.setTicketNo(generateTicketNo(message.getOrderNo(), i));
            ticket.setUserId(message.getUserId());
            ticket.setSessionId(message.getSessionId());
            ticket.setTicketTypeId(message.getTicketTypeId());
            ticket.setStatus(1);
            // ⚠️ 二维码内容应包含签名（防伪造），学习项目简化为「票号 + 随机串」
            //    生产实现：HMAC-SHA256(ticketNo + timestamp, secret)
            ticket.setQrCode("QR_" + ticket.getTicketNo() + "_"
                    + ThreadLocalRandom.current().nextInt(100000, 999999));
            try {
                orderTicketMapper.insert(ticket);
            } catch (org.springframework.dao.DuplicateKeyException e) {
                // 重复出票（MQ 重复消费）→ 忽略即可，这正是唯一索引的价值
                log.info("[出票] 票号已存在，跳过（幂等）: ticketNo={}", ticket.getTicketNo());
            }
        }
    }

    /**
     * 生成票号：{@code T + 订单号后 12 位 + 2 位序号}。
     *
     * @param orderNo 订单号
     * @param index   序号（从 0 开始）
     * @return 票号
     */
    private String generateTicketNo(String orderNo, int index) {
        String suffix = orderNo.length() > 12
                ? orderNo.substring(orderNo.length() - 12) : orderNo;
        return String.format("T%s%02d", suffix, index + 1);
    }

    /**
     * 写「15 分钟延时消息」到 Outbox。
     *
     * @param message    出票消息
     * @param expireTime 支付截止时间
     */
    private void saveTimeoutOutboxMessage(OrderIssueMessage message, LocalDateTime expireTime) {
        OrderTimeoutMessage timeoutMessage = OrderTimeoutMessage.of(
                message.getOrderId(), message.getOrderNo(), message.getUserId(),
                message.getSessionId(), message.getTicketTypeId(), message.getQuantity(),
                expireTime, message.getTraceId(), 1);

        OutboxMessage outbox = new OutboxMessage();
        outbox.setBizType("ORDER_DELAY");
        outbox.setBizId(message.getOrderId());
        outbox.setExchange(MqConstants.EXCHANGE_ORDER);
        // ⚠️ 路由键是 order.delay（进延时队列），不是 order.timeout
        outbox.setRoutingKey(MqConstants.RK_ORDER_DELAY);
        outbox.setPayload(toJson(timeoutMessage));
        outbox.setStatus(0);
        outbox.setRetryCount(0);
        outbox.setNextRetryTime(LocalDateTime.now());
        outboxMessageMapper.insert(outbox);
    }

    /**
     * 按订单号加载订单（不存在时抛业务异常）。
     *
     * @param orderNo 订单号
     * @return 订单实体
     */
    private ReservationOrder loadOrderByNo(String orderNo) {
        return BizException.notNull(
                reservationOrderMapper.selectOne(
                        Wrappers.<ReservationOrder>lambdaQuery()
                                .eq(ReservationOrder::getOrderNo, orderNo)),
                ResultCode.ORDER_NOT_FOUND);
    }

    /**
     * 生成我方支付单号。
     *
     * @param orderNo 订单号
     * @return 支付单号
     */
    private String generateOutTradeNo(String orderNo) {
        return "PAY" + orderNo + ThreadLocalRandom.current().nextInt(1000, 10000);
    }

    /**
     * 对象转 JSON（序列化失败时返回空对象，不中断主流程）。
     *
     * @param obj 对象
     * @return JSON 字符串
     */
    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            log.error("[消息序列化] 失败", e);
            return "{}";
        }
    }
}
