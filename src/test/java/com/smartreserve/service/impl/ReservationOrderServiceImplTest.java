package com.smartreserve.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.smartreserve.common.constant.LuaScriptConstants;
import com.smartreserve.common.constant.RedisKeyConstants;
import com.smartreserve.common.enums.OrderStatus;
import com.smartreserve.common.enums.SessionStatus;
import com.smartreserve.common.exception.BizException;
import com.smartreserve.common.result.ResultCode;
import com.smartreserve.common.util.RedisUtil;
import com.smartreserve.config.properties.ReservationProperties;
import com.smartreserve.entity.ReservationOrder;
import com.smartreserve.entity.SessionInfo;
import com.smartreserve.entity.TicketType;
import com.smartreserve.mapper.OrderTicketMapper;
import com.smartreserve.mapper.OutboxMessageMapper;
import com.smartreserve.mapper.PaymentRecordMapper;
import com.smartreserve.mapper.ReservationOrderMapper;
import com.smartreserve.mapper.StockFlowMapper;
import com.smartreserve.mapper.TicketTypeMapper;
import com.smartreserve.service.OrderPaymentService;
import com.smartreserve.service.OrderPersistenceService;
import com.smartreserve.service.SessionService;
import com.smartreserve.service.WaitlistService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link ReservationOrderServiceImpl#submitReservation} 抢票主链路单元测试。
 *
 * <p><b>为什么要测它</b>：这是全项目并发风险最高的一段代码 ——
 * 幂等 → 场次校验 → 限购占用 → 库存预扣 → 订单 + Outbox 同事务。
 * 任一步的「失败回滚」或「分支短路」写错，都会直接表现为超卖、限购失效或库存泄漏。</p>
 *
 * <p><b>本测试覆盖</b>：幂等短路、场次不可约、限购超限、库存未就绪、库存不足、
 * 成功路径的返回值，以及失败时对 Redis 副作用的补偿行为。</p>
 *
 * <p><b>⚠️ 测试边界（诚实声明）</b>：本类用 Mockito 替身，只能验证
 * <b>分支走向、调用顺序与补偿动作</b>；它<b>无法</b>验证
 * 「Lua 脚本在 Redis 中真的原子」「DB 条件更新真的挡住了并发」。
 * 那两条必须有真实 Redis + MySQL 的集成测试（见 README「未完成」清单）。</p>
 *
 * @author smart-reserve
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ReservationOrderServiceImpl 抢票主链路")
class ReservationOrderServiceImplTest {

    private static final Long USER_ID = 7L;
    private static final Long SESSION_ID = 1L;
    private static final Long TICKET_TYPE_ID = 100L;
    private static final String REQUEST_ID = "req-0001";

    @Mock
    private ReservationOrderMapper reservationOrderMapper;
    @Mock
    private TicketTypeMapper ticketTypeMapper;
    @Mock
    private StockFlowMapper stockFlowMapper;
    @Mock
    private OrderTicketMapper orderTicketMapper;
    @Mock
    private PaymentRecordMapper paymentRecordMapper;
    @Mock
    private OutboxMessageMapper outboxMessageMapper;
    @Mock
    private SessionService sessionService;
    @Mock
    private WaitlistService waitlistService;
    @Mock
    private OrderPersistenceService orderPersistenceService;
    @Mock
    private OrderPaymentService orderPaymentService;
    @Mock
    private RedisUtil redisUtil;

    private ReservationOrderServiceImpl service;

    @BeforeEach
    void setUp() {
        // 依赖顺序必须与 Lombok @RequiredArgsConstructor 生成的构造器一致（字段声明顺序）
        service = new ReservationOrderServiceImpl(
                reservationOrderMapper,
                ticketTypeMapper,
                stockFlowMapper,
                orderTicketMapper,
                paymentRecordMapper,
                outboxMessageMapper,
                sessionService,
                waitlistService,
                orderPersistenceService,
                orderPaymentService,
                redisUtil,
                new ReservationProperties(),
                new ObjectMapper());
    }

    // ------------------------------------------------------------------
    //  测试夹具
    // ------------------------------------------------------------------

    private SessionInfo sessionWithStatus(SessionStatus status) {
        SessionInfo session = new SessionInfo();
        session.setId(SESSION_ID);
        session.setStatus(status.getCode());
        // 售卖窗口覆盖当前时间
        session.setSaleStartTime(LocalDateTime.now().minusHours(1));
        session.setSaleEndTime(LocalDateTime.now().plusHours(1));
        return session;
    }

    private TicketType ticketType(int perUserLimit) {
        TicketType ticketType = new TicketType();
        ticketType.setId(TICKET_TYPE_ID);
        ticketType.setSessionId(SESSION_ID);
        ticketType.setPerUserLimit(perUserLimit);
        ticketType.setTotalStock(10);
        return ticketType;
    }

    private void givenIdempotentPass() {
        when(redisUtil.setIfAbsent(anyString(), any(), anyLong())).thenReturn(Boolean.TRUE);
    }

    private void givenQuotaResult(long result) {
        when(redisUtil.executeLua(
                eq(LuaScriptConstants.QUOTA_CHECK_AND_OCCUPY_SCRIPT), anyList(), any(), any(), any(), any()))
                .thenReturn(result);
    }

    private void givenStockDeductResult(long result) {
        when(redisUtil.executeLua(
                eq(LuaScriptConstants.STOCK_DEDUCT_SCRIPT), anyList(), any(), any()))
                .thenReturn(result);
    }

    private static BizException catchBizException(Runnable action) {
        try {
            action.run();
        } catch (BizException e) {
            return e;
        }
        throw new AssertionError("期望抛出 BizException，但方法正常返回了");
    }

    // ------------------------------------------------------------------
    //  一、幂等
    // ------------------------------------------------------------------

    @Nested
    @DisplayName("一、幂等短路")
    class Idempotent {

        @Test
        @DisplayName("重复提交（幂等键已存在）应直接拒绝，且不触碰后续任何依赖")
        void duplicateSubmitIsRejectedEarly() {
            when(redisUtil.setIfAbsent(anyString(), any(), anyLong())).thenReturn(Boolean.FALSE);

            assertThatThrownBy(() -> service.submitReservation(USER_ID, SESSION_ID, TICKET_TYPE_ID, 1, REQUEST_ID))
                    .isInstanceOf(BizException.class)
                    .satisfies(e -> assertThat(((BizException) e).getCode())
                            .isEqualTo(ResultCode.ORDER_DUPLICATE_SUBMIT.getCode()));

            // 幂等短路发生在 try 块之前，因此不查场次、不扣库存、不落库
            verifyNoInteractions(sessionService, ticketTypeMapper, orderPersistenceService);
            // ⚠️ 重复请求不能删除幂等键，否则「防重复」会失效
            verify(redisUtil, never()).delete(anyString());
        }

        @Test
        @DisplayName("首次请求才占用幂等键，且 TTL 使用 IDEMPOTENT 常量")
        void firstRequestOccupiesIdempotentKey() {
            givenIdempotentPass();
            when(sessionService.getSessionEntity(SESSION_ID)).thenReturn(sessionWithStatus(SessionStatus.ON_SALE));
            when(ticketTypeMapper.selectById(TICKET_TYPE_ID)).thenReturn(ticketType(2));
            givenQuotaResult(1L);
            givenStockDeductResult(-1L); // 库存未预热，快速失败以便断言

            catchBizException(() -> service.submitReservation(USER_ID, SESSION_ID, TICKET_TYPE_ID, 1, REQUEST_ID));

            verify(redisUtil).setIfAbsent(
                    org.mockito.ArgumentMatchers.contains(String.valueOf(REQUEST_ID)),
                    any(),
                    eq(RedisKeyConstants.Ttl.IDEMPOTENT));
        }
    }

    // ------------------------------------------------------------------
    //  二、失败分支与补偿
    // ------------------------------------------------------------------

    @Nested
    @DisplayName("二、失败分支与 Redis 补偿")
    class FailureAndCompensation {

        @Test
        @DisplayName("场次不在售：拒绝，且不占用限购/库存，幂等键被清理以允许重试")
        void sessionNotOnSaleIsRejected() {
            givenIdempotentPass();
            when(sessionService.getSessionEntity(SESSION_ID)).thenReturn(sessionWithStatus(SessionStatus.DRAFT));

            BizException e = catchBizException(
                    () -> service.submitReservation(USER_ID, SESSION_ID, TICKET_TYPE_ID, 1, REQUEST_ID));

            assertThat(e.getCode()).isEqualTo(ResultCode.SESSION_NOT_ON_SALE.getCode());
            verifyNoInteractions(ticketTypeMapper, orderPersistenceService);
            // 未走到限购/库存，因此不应有回滚脚本调用
            verify(redisUtil, never()).executeLua(
                    eq(LuaScriptConstants.QUOTA_RELEASE_SCRIPT), anyList(), any(), any());
            verify(redisUtil, never()).executeLua(
                    eq(LuaScriptConstants.STOCK_ROLLBACK_SCRIPT), anyList(), any(), any(), any());
            // 但幂等键必须清理
            verify(redisUtil).delete(anyString());
        }

        @Test
        @DisplayName("超出限购：拒绝，且不预扣库存（限购在前是刻意的顺序设计）")
        void quotaExceededStopsBeforeStockDeduct() {
            givenIdempotentPass();
            when(sessionService.getSessionEntity(SESSION_ID)).thenReturn(sessionWithStatus(SessionStatus.ON_SALE));
            when(ticketTypeMapper.selectById(TICKET_TYPE_ID)).thenReturn(ticketType(2));
            givenQuotaResult(0L);

            BizException e = catchBizException(
                    () -> service.submitReservation(USER_ID, SESSION_ID, TICKET_TYPE_ID, 1, REQUEST_ID));

            assertThat(e.getCode()).isEqualTo(ResultCode.ORDER_PER_USER_LIMIT_EXCEEDED.getCode());
            // 限购占用失败 → 不应触碰库存脚本
            verify(redisUtil, never()).executeLua(
                    eq(LuaScriptConstants.STOCK_DEDUCT_SCRIPT), anyList(), any(), any());
            // 限购未占用成功，无需释放
            verify(redisUtil, never()).executeLua(
                    eq(LuaScriptConstants.QUOTA_RELEASE_SCRIPT), anyList(), any(), any());
            verify(redisUtil).delete(anyString());
            verifyNoInteractions(orderPersistenceService);
        }

        @Test
        @DisplayName("库存未预热（Lua 返回 -1）：快速失败，绝不降级为查库扣减")
        void stockNotReadyFailsFast() {
            givenIdempotentPass();
            when(sessionService.getSessionEntity(SESSION_ID)).thenReturn(sessionWithStatus(SessionStatus.ON_SALE));
            when(ticketTypeMapper.selectById(TICKET_TYPE_ID)).thenReturn(ticketType(2));
            givenQuotaResult(1L);
            givenStockDeductResult(-1L);

            BizException e = catchBizException(
                    () -> service.submitReservation(USER_ID, SESSION_ID, TICKET_TYPE_ID, 1, REQUEST_ID));

            assertThat(e.getCode()).isEqualTo(ResultCode.STOCK_NOT_READY.getCode());
            verifyNoInteractions(orderPersistenceService);
            // 已占用限购 → 必须释放；未扣成功库存 → 不应回补
            verify(redisUtil).executeLua(
                    eq(LuaScriptConstants.QUOTA_RELEASE_SCRIPT), anyList(), any(), any());
            verify(redisUtil, never()).executeLua(
                    eq(LuaScriptConstants.STOCK_ROLLBACK_SCRIPT), anyList(), any(), any(), any());
            verify(redisUtil).delete(anyString());
        }

        @Test
        @DisplayName("库存不足（Lua 返回 0）：拒绝并释放已占用的限购额度")
        void stockNotEnoughReleasesQuota() {
            givenIdempotentPass();
            when(sessionService.getSessionEntity(SESSION_ID)).thenReturn(sessionWithStatus(SessionStatus.ON_SALE));
            when(ticketTypeMapper.selectById(TICKET_TYPE_ID)).thenReturn(ticketType(2));
            givenQuotaResult(1L);
            givenStockDeductResult(0L);

            BizException e = catchBizException(
                    () -> service.submitReservation(USER_ID, SESSION_ID, TICKET_TYPE_ID, 1, REQUEST_ID));

            assertThat(e.getCode()).isEqualTo(ResultCode.STOCK_NOT_ENOUGH.getCode());
            verifyNoInteractions(orderPersistenceService);
            verify(redisUtil).executeLua(
                    eq(LuaScriptConstants.QUOTA_RELEASE_SCRIPT), anyList(), any(), any());
            // 库存压根没扣成功 → 不需要回补（重复回补会产生幽灵库存）
            verify(redisUtil, never()).executeLua(
                    eq(LuaScriptConstants.STOCK_ROLLBACK_SCRIPT), anyList(), any(), any(), any());
            verify(redisUtil).delete(anyString());
        }

        @Test
        @DisplayName("票种不存在：拒绝，且不占用限购")
        void ticketTypeNotFoundIsRejected() {
            givenIdempotentPass();
            when(sessionService.getSessionEntity(SESSION_ID)).thenReturn(sessionWithStatus(SessionStatus.ON_SALE));
            when(ticketTypeMapper.selectById(TICKET_TYPE_ID)).thenReturn(null);

            BizException e = catchBizException(
                    () -> service.submitReservation(USER_ID, SESSION_ID, TICKET_TYPE_ID, 1, REQUEST_ID));

            assertThat(e.getCode()).isEqualTo(ResultCode.TICKET_TYPE_NOT_FOUND.getCode());
            verify(redisUtil, never()).executeLua(
                    eq(LuaScriptConstants.QUOTA_CHECK_AND_OCCUPY_SCRIPT), anyList(), any(), any(), any(), any());
            verifyNoInteractions(orderPersistenceService);
        }
    }

    // ------------------------------------------------------------------
    //  四、支付（回归测试）
    // ------------------------------------------------------------------

    @Nested
    @DisplayName("四、发起支付")
    class CreatePayment {

        /**
         * 回归测试：2026-09-17 联调实测发现的 Bug。
         *
         * <p>原实现里，免费订单（金额 0）在 10→20 的 CAS 之后就直接 return，
         * 既没有支付流水、也没有任何回调会把订单推下去，
         * 于是免费订单<b>永久卡在「支付中」</b>：
         * {@code payable} 只认 10、{@code cancellable} 也只认 10，
         * 用户既付不了款也取消不掉，永远拿不到可用票券。</p>
         *
         * <p>本用例锁住修复后的行为：免费订单必须被直接推到 30 已支付，
         * 且<b>不</b>写支付流水（免费单不走渠道，没有流水可对账）。</p>
         */
        @Test
        @DisplayName("免费订单：直接置为已支付，且不落支付流水")
        void freeOrderIsMarkedPaidDirectly() {
            ReservationOrder order = new ReservationOrder();
            order.setId(999L);
            order.setOrderNo("R-FREE-0001");
            order.setUserId(USER_ID);
            order.setStatus(OrderStatus.PENDING_PAY.getCode());
            order.setTotalAmountCent(0);
            order.setExpireTime(LocalDateTime.now().plusMinutes(10));

            when(reservationOrderMapper.selectOne(any())).thenReturn(order);
            when(reservationOrderMapper.updateStatusCas(any(), any(), any())).thenReturn(1);
            when(reservationOrderMapper.updateStatusForPaidCas(any(), any(), any())).thenReturn(1);

            String outTradeNo = service.createPayment(USER_ID, "R-FREE-0001", 3);

            assertThat(outTradeNo).isEqualTo("FREE_R-FREE-0001");
            verify(reservationOrderMapper).updateStatusForPaidCas(
                    eq(999L), eq(OrderStatus.PAID.getCode()), any());
            // 免费单绝不能产生支付流水（没有渠道流水可对账）
            // ⚠️ 必须指定类型：BaseMapper 同时有 insert(T) 与 insert(Collection<T>)，any() 会编译期歧义
            verify(paymentRecordMapper, never()).insert(any(com.smartreserve.entity.PaymentRecord.class));
        }
    }

    // ------------------------------------------------------------------
    //  三、成功路径
    // ------------------------------------------------------------------

    @Nested
    @DisplayName("三、成功路径")
    class HappyPath {

        @Test
        @DisplayName("全部校验通过：返回订单号，落库一次，且不清理幂等键")
        void successfulSubmitReturnsOrderNo() {
            givenIdempotentPass();
            when(sessionService.getSessionEntity(SESSION_ID)).thenReturn(sessionWithStatus(SessionStatus.ON_SALE));
            when(ticketTypeMapper.selectById(TICKET_TYPE_ID)).thenReturn(ticketType(2));
            givenQuotaResult(1L);
            givenStockDeductResult(1L);

            ReservationOrder saved = new ReservationOrder();
            saved.setOrderNo("R20260917000001");
            when(orderPersistenceService.saveOrderWithIssueMessage(
                    eq(USER_ID), any(SessionInfo.class), any(TicketType.class), eq(2), eq(REQUEST_ID), any()))
                    .thenReturn(saved);

            String orderNo = service.submitReservation(USER_ID, SESSION_ID, TICKET_TYPE_ID, 2, REQUEST_ID);

            assertThat(orderNo).isEqualTo("R20260917000001");
            verify(orderPersistenceService).saveOrderWithIssueMessage(
                    eq(USER_ID), any(SessionInfo.class), any(TicketType.class), eq(2), eq(REQUEST_ID), any());
            // 成功链路不得回滚、不得清理幂等键
            verify(redisUtil, never()).executeLua(
                    eq(LuaScriptConstants.STOCK_ROLLBACK_SCRIPT), anyList(), any(), any(), any());
            verify(redisUtil, never()).executeLua(
                    eq(LuaScriptConstants.QUOTA_RELEASE_SCRIPT), anyList(), any(), any());
            verify(redisUtil, never()).delete(anyString());
        }
    }
}