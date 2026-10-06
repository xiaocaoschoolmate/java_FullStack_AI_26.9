package com.smartreserve.integration;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.smartreserve.common.constant.RedisKeyConstants;
import com.smartreserve.common.enums.OrderStatus;
import com.smartreserve.common.enums.SessionStatus;
import com.smartreserve.entity.ReservationOrder;
import com.smartreserve.entity.SessionInfo;
import com.smartreserve.entity.TicketType;
import com.smartreserve.mapper.ReservationOrderMapper;
import com.smartreserve.mapper.SessionInfoMapper;
import com.smartreserve.mapper.TicketTypeMapper;
import com.smartreserve.service.ReservationOrderService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 集成测试：<b>并发取消同一订单时，副作用只执行一次</b>（对应 README 缺口 #9）
 *
 * <p><b>【验证的机制】</b>：订单状态 CAS
 * （{@code UPDATE ... SET status=50 WHERE id=? AND status=10}）。</p>
 *
 * <p><b>【为什么这个场景危险】</b>：
 * 取消订单要回补库存（Redis +1、DB {@code sold_stock} −1）。
 * 若没有 CAS 保护，10 个并发取消会让库存被回补 10 次 ——
 * 结果是「剩余票数比实际多」，也就是<b>幽灵库存</b>，后续必然超卖。</p>
 *
 * <p><b>【断言为什么盯「回补次数」而不是「状态」】</b>：
 * 状态最终一定停在 50（无论 CAS 与否，最后一次写入总是 50）。
 * 真正能区分「CAS 生效」和「CAS 失效」的是<b>副作用执行了几次</b>，
 * 所以断言 {@code sold_stock} 恰好减 1。</p>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@SpringBootTest
@ActiveProfiles("dev")
@DisplayName("集成测试-并发取消订单")
class OrderStatusCasIT {

    @Autowired
    private ReservationOrderService reservationOrderService;
    @Autowired
    private SessionInfoMapper sessionInfoMapper;
    @Autowired
    private TicketTypeMapper ticketTypeMapper;
    @Autowired
    private ReservationOrderMapper reservationOrderMapper;
    @Autowired
    private RedisTemplate<String, Object> redisTemplate;

    private static final long SESSION_ID = 9000000000000000011L;
    private static final long TICKET_TYPE_ID = 9000000000000000012L;
    private static final long ORDER_ID = 9000000000000000013L;
    private static final long USER_ID = 8000000000000000011L;
    private static final String ORDER_NO = "IT-CAS-0001";

    /** 并发取消的线程数 —— 只要 >1 就能暴露「重复回补」 */
    private static final int CONCURRENCY = 10;

    /** 初始已售数：订单处于「待支付」意味着这 1 张已经出票并计入 sold_stock */
    private static final int INITIAL_SOLD = 1;

    private String stockKey() {
        return String.format(RedisKeyConstants.STOCK_TICKET, SESSION_ID, TICKET_TYPE_ID);
    }

    @BeforeEach
    void setUp() {
        cleanup();
        prepareData();
    }

    @AfterEach
    void tearDown() {
        cleanup();
    }

    private void cleanup() {
        redisTemplate.delete(List.of(stockKey()));
        reservationOrderMapper.deleteById(ORDER_ID);
        ticketTypeMapper.deleteById(TICKET_TYPE_ID);
        sessionInfoMapper.deleteById(SESSION_ID);
    }

    private void prepareData() {
        SessionInfo session = new SessionInfo();
        session.setId(SESSION_ID);
        session.setSessionNo("IT" + SESSION_ID);
        session.setTitle("集成测试场次-并发取消");
        session.setCategory(1);
        session.setVenueName("测试场馆");
        session.setAddress("测试地址");
        session.setStatus(SessionStatus.ON_SALE.getCode());
        session.setSaleStartTime(LocalDateTime.now().minusHours(1));
        session.setSaleEndTime(LocalDateTime.now().plusHours(1));
        session.setStartTime(LocalDateTime.now().plusDays(1));
        session.setEndTime(LocalDateTime.now().plusDays(1).plusHours(8));
        session.setTotalStock(10);
        session.setPerUserLimit(1);
        sessionInfoMapper.insert(session);

        TicketType ticketType = new TicketType();
        ticketType.setId(TICKET_TYPE_ID);
        ticketType.setSessionId(SESSION_ID);
        ticketType.setName("集成测试票种-取消");
        ticketType.setPriceCent(10000);
        ticketType.setTotalStock(10);
        ticketType.setSoldStock(INITIAL_SOLD);
        ticketType.setLockedStock(0);
        ticketType.setPerUserLimit(1);
        ticketType.setTicketKind(2);
        ticketType.setStatus(1);
        ticketTypeMapper.insert(ticketType);

        // 订单处于「待支付」—— 表示已出票（sold_stock 已含这 1 张），可以取消
        ReservationOrder order = new ReservationOrder();
        order.setId(ORDER_ID);
        order.setOrderNo(ORDER_NO);
        order.setUserId(USER_ID);
        order.setSessionId(SESSION_ID);
        order.setTicketTypeId(TICKET_TYPE_ID);
        order.setTicketTypeName("集成测试票种-取消");
        order.setQuantity(1);
        order.setUnitPriceCent(10000);
        order.setTotalAmountCent(10000);
        order.setStatus(OrderStatus.PENDING_PAY.getCode());
        order.setRequestId("it-cas-req-1");
        order.setExpireTime(LocalDateTime.now().plusMinutes(15));
        order.setSource(1);
        reservationOrderMapper.insert(order);

        // Redis 侧：库存预热为「还没被这张订单占用的余量」
        redisTemplate.opsForValue().set(stockKey(), 9);
    }

    @Test
    @DisplayName("10 线程并发取消同一订单：状态只流转一次，库存只回补一次")
    void concurrentCancelShouldOnlyRollbackOnce() throws Exception {
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch finishGate = new CountDownLatch(CONCURRENCY);
        AtomicInteger noExceptionCount = new AtomicInteger();

        ExecutorService pool = Executors.newFixedThreadPool(CONCURRENCY);
        try {
            for (int i = 0; i < CONCURRENCY; i++) {
                pool.submit(() -> {
                    try {
                        startGate.await();
                        // cancelReservation 在 CAS 失败时是「记日志 + return」，
                        // 不抛异常 —— 所以这里统计的是「没抛异常的次数」，
                        // 它应当接近 CONCURRENCY（说明调用方都安全返回了）
                        reservationOrderService.cancelReservation(USER_ID, ORDER_NO);
                        noExceptionCount.incrementAndGet();
                    } catch (Exception ignored) {
                        // 抛出业务异常也属正常（如状态已变更）
                    } finally {
                        finishGate.countDown();
                    }
                });
            }

            startGate.countDown();
            assertThat(finishGate.await(60, TimeUnit.SECONDS))
                    .as("所有线程应在 60 秒内完成")
                    .isTrue();
        } finally {
            pool.shutdownNow();
        }

        ReservationOrder after = reservationOrderMapper.selectById(ORDER_ID);
        TicketType ticketAfter = ticketTypeMapper.selectById(TICKET_TYPE_ID);
        Object remainingRaw = redisTemplate.opsForValue().get(stockKey());
        int remaining = remainingRaw == null ? 0 : Integer.parseInt(remainingRaw.toString());

        System.out.printf("[并发取消] 无异常返回=%d, 最终状态=%d, sold_stock=%d, Redis 剩余=%d%n",
                noExceptionCount.get(), after.getStatus(), ticketAfter.getSoldStock(), remaining);

        // ---------- 核心断言 ----------
        assertThat(after.getStatus())
                .as("订单最终状态应为「已取消」")
                .isEqualTo(OrderStatus.CANCELLED.getCode());

        assertThat(ticketAfter.getSoldStock())
                .as("⚠️ 关键：sold_stock 只能减 1 —— 若减了多次说明 CAS 失效，产生了幽灵库存")
                .isEqualTo(INITIAL_SOLD - 1);

        assertThat(remaining)
                .as("Redis 库存只应回补 1 张（9 → 10），回补多次就是幽灵库存")
                .isEqualTo(10);
    }
}
