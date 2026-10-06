package com.smartreserve.integration;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.smartreserve.common.constant.RedisKeyConstants;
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
 * 集成测试：<b>抢票幂等性</b>（对应 README 缺口 #9）
 *
 * <p><b>【验证的机制】</b>：三层幂等防护中的前两层
 * <ol>
 *   <li><b>Redis SETNX 快路径</b>：{@code SETNX idem:{userId}:{requestId}} ——
 *       抢不到直接抛「请勿重复提交」；</li>
 *   <li><b>DB 唯一索引兜底</b>：{@code uk_request_id} —— Redis 挂了也不会重复下单。</li>
 * </ol></p>
 *
 * <p><b>【为什么必须用集成测试】</b>：
 * 这两层机制的本质都是「<b>并发下的互斥</b>」——
 * SETNX 的原子性、唯一索引的冲突检测，都需要真实的 Redis / MySQL 参与。
 * Mockito 替身永远返回预设值，无法复现「谁先抢到」的竞争。</p>
 *
 * <p><b>【断言设计】</b>：
 * 用同一个 {@code requestId} 并发提交，最终<b>只能有 1 单落库</b>。
 * 注意这里不看「成功数」——因为 SETNX 抢不到的线程会抛异常，
 * 真正要守住的是<b>数据库里那 1 行</b>：多一行就是重复下单，用户会被重复扣款。</p>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@SpringBootTest
@ActiveProfiles("dev")
@DisplayName("集成测试-抢票幂等")
class ReservationIdempotentIT {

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

    private static final long SESSION_ID = 9000000000000000031L;
    private static final long TICKET_TYPE_ID = 9000000000000000032L;
    private static final long USER_ID = 8000000000000000031L;

    /** 库存给足（100），确保「只落 1 单」不是因为库存不足，而是幂等生效 */
    private static final int TOTAL_STOCK = 100;
    private static final int CONCURRENCY = 10;

    /** ⚠️ 所有线程共用同一个 requestId —— 这就是「重复提交」的模拟 */
    private static final String SHARED_REQUEST_ID = "it-idem-shared-req-1";

    private String stockKey() {
        return String.format(RedisKeyConstants.STOCK_TICKET, SESSION_ID, TICKET_TYPE_ID);
    }

    @BeforeEach
    void setUp() {
        cleanup();
        prepareData();
        redisTemplate.opsForValue().set(stockKey(), TOTAL_STOCK);
    }

    @AfterEach
    void tearDown() {
        cleanup();
    }

    private void cleanup() {
        // ⚠️ 幂等 Key 必须清 —— 否则下一次运行会被自己的幂等键拦住
        redisTemplate.delete(List.of(
                stockKey(),
                String.format(RedisKeyConstants.IDEMPOTENT_REQUEST, USER_ID, SHARED_REQUEST_ID)));
        reservationOrderMapper.delete(Wrappers.<ReservationOrder>lambdaQuery()
                .eq(ReservationOrder::getSessionId, SESSION_ID));
        ticketTypeMapper.deleteById(TICKET_TYPE_ID);
        sessionInfoMapper.deleteById(SESSION_ID);
    }

    private void prepareData() {
        SessionInfo session = new SessionInfo();
        session.setId(SESSION_ID);
        session.setSessionNo("IT" + SESSION_ID);
        session.setTitle("集成测试场次-幂等");
        session.setCategory(1);
        session.setVenueName("测试场馆");
        session.setAddress("测试地址");
        session.setStatus(SessionStatus.ON_SALE.getCode());
        session.setSaleStartTime(LocalDateTime.now().minusHours(1));
        session.setSaleEndTime(LocalDateTime.now().plusHours(1));
        session.setStartTime(LocalDateTime.now().plusDays(1));
        session.setEndTime(LocalDateTime.now().plusDays(1).plusHours(8));
        session.setTotalStock(TOTAL_STOCK);
        session.setPerUserLimit(10);
        sessionInfoMapper.insert(session);

        TicketType ticketType = new TicketType();
        ticketType.setId(TICKET_TYPE_ID);
        ticketType.setSessionId(SESSION_ID);
        ticketType.setName("集成测试票种-幂等");
        ticketType.setPriceCent(10000);
        ticketType.setTotalStock(TOTAL_STOCK);
        ticketType.setSoldStock(0);
        ticketType.setLockedStock(0);
        ticketType.setPerUserLimit(10);
        ticketType.setTicketKind(2);
        ticketType.setStatus(1);
        ticketTypeMapper.insert(ticketType);
    }

    @Test
    @DisplayName("10 线程共用同一 requestId 提交：DB 只能落 1 单")
    void concurrentSameRequestIdShouldCreateOnlyOneOrder() throws Exception {
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch finishGate = new CountDownLatch(CONCURRENCY);
        AtomicInteger successCount = new AtomicInteger();
        AtomicInteger rejectedCount = new AtomicInteger();

        ExecutorService pool = Executors.newFixedThreadPool(CONCURRENCY);
        try {
            for (int i = 0; i < CONCURRENCY; i++) {
                pool.submit(() -> {
                    try {
                        startGate.await();
                        reservationOrderService.submitReservation(
                                USER_ID, SESSION_ID, TICKET_TYPE_ID, 1, SHARED_REQUEST_ID);
                        successCount.incrementAndGet();
                    } catch (Exception e) {
                        // 预期：重复提交抛 ORDER_DUPLICATE_SUBMIT
                        rejectedCount.incrementAndGet();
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

        Long orderCount = reservationOrderMapper.selectCount(
                Wrappers.<ReservationOrder>lambdaQuery()
                        .eq(ReservationOrder::getSessionId, SESSION_ID)
                        .eq(ReservationOrder::getRequestId, SHARED_REQUEST_ID));

        System.out.printf("[幂等] 成功=%d, 被拒=%d, DB 落单数=%d%n",
                successCount.get(), rejectedCount.get(), orderCount);

        // ---------- 核心断言 ----------
        assertThat(orderCount)
                .as("⚠️ 关键：同一 requestId 在 DB 里只能有 1 行 —— 多一行就是重复下单")
                .isEqualTo(1);

        assertThat(successCount.get())
                .as("最多只有 1 个线程能抢到 SETNX，其余都应被幂等拦截")
                .isLessThanOrEqualTo(1);
    }
}
