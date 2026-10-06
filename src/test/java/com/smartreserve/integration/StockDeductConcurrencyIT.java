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
 * 集成测试：<b>并发抢票的防超卖正确性</b>（对应 README 缺口 #9）
 *
 * <p><b>【为什么这个测试只能用集成测试，单测做不到】</b></p>
 * <table border="1">
 *   <tr><th>被验证的机制</th><th>单测（Mockito）能否覆盖</th></tr>
 *   <tr><td>Redis Lua 的「检查 + DECRBY」原子性</td>
 *       <td>❌ 单测把 Redis 替身了，"原子"这件事压根没被执行</td></tr>
 *   <tr><td>真实并发下的竞争结果</td>
 *       <td>❌ 替身不参与竞争，永远返回预设值</td></tr>
 *   <tr><td>DB 条件更新（{@code WHERE ... >= qty}）</td>
 *       <td>❌ 替身直接返回 rows，行锁与并发完全没参与</td></tr>
 * </table>
 *
 * <p><b>【断言设计的巧思：用「守恒」而不是「恰好 10 单」】</b></p>
 * <p>直觉上应该断言「成功数 == 10」。但这个项目在抢票链路上还有
 * 限购、幂等、场次时间窗口等多重校验，任何一环拒绝都会让成功数小于 10 ——
 * 那样断言就会因为「没测到超卖」而失败，属于<b>假阴性</b>。</p>
 * <p>真正要证明的是<b>不变量</b>：<b>成功数 + 剩余库存 ≡ 初始库存</b>。
 * 只要这个等式成立，就说明「每成功一单恰好扣掉一张」，超卖在数学上不可能发生。
 * 这个断言无论其他校验怎么拒绝都成立，因此更稳健。</p>
 *
 * <p><b>【⚠️ 为什么不能加 {@code @Transactional}】</b>：
 * 加了之后所有子线程会共享测试方法的外层事务，
 * 并发行为被串行化 → 测出来的"不超卖"是假的。
 * 因此这里只能<b>手工清理</b>（见 {@link #cleanup()}）。</p>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@SpringBootTest
@ActiveProfiles("dev")
@DisplayName("集成测试-并发抢票不超卖")
class StockDeductConcurrencyIT {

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

    /** 测试专用 ID 段 —— 刻意远离真实数据，避免误伤 */
    private static final long SESSION_ID = 9000000000000000001L;
    private static final long TICKET_TYPE_ID = 9000000000000000002L;

    /** 库存 10 张，100 个并发抢 —— 若能超卖，成功数必然 > 10 */
    private static final int TOTAL_STOCK = 10;
    private static final int CONCURRENCY = 100;

    private String stockKey() {
        return String.format(RedisKeyConstants.STOCK_TICKET, SESSION_ID, TICKET_TYPE_ID);
    }

    @BeforeEach
    void setUp() {
        cleanup();
        prepareSessionAndTicketType();
        // 预热 Redis 库存 —— 抢票链路的 Lua 脚本要求 key 已存在，
        // 否则返回 -1（业务侧抛 STOCK_NOT_READY）
        redisTemplate.opsForValue().set(stockKey(), TOTAL_STOCK);
    }

    @AfterEach
    void tearDown() {
        cleanup();
    }

    /**
     * 清理测试痕迹。
     *
     * <p>⚠️ Redis 不参与数据库事务，{@code @Transactional} 管不到它，
     * 必须手工 DEL；DB 侧因为没开事务，也要手工删。</p>
     */
    private void cleanup() {
        redisTemplate.delete(List.of(stockKey()));
        reservationOrderMapper.delete(Wrappers.<ReservationOrder>lambdaQuery()
                .eq(ReservationOrder::getSessionId, SESSION_ID));
        ticketTypeMapper.deleteById(TICKET_TYPE_ID);
        sessionInfoMapper.deleteById(SESSION_ID);
    }

    private void prepareSessionAndTicketType() {
        SessionInfo session = new SessionInfo();
        session.setId(SESSION_ID);
        session.setSessionNo("IT" + SESSION_ID);
        session.setTitle("集成测试场次-并发抢票");
        session.setCategory(1);
        session.setVenueName("测试场馆");
        session.setAddress("测试地址");
        session.setStatus(SessionStatus.ON_SALE.getCode());
        session.setSaleStartTime(LocalDateTime.now().minusHours(1));
        session.setSaleEndTime(LocalDateTime.now().plusHours(1));
        session.setStartTime(LocalDateTime.now().plusDays(1));
        session.setEndTime(LocalDateTime.now().plusDays(1).plusHours(8));
        session.setTotalStock(TOTAL_STOCK);
        session.setPerUserLimit(1);
        sessionInfoMapper.insert(session);

        TicketType ticketType = new TicketType();
        ticketType.setId(TICKET_TYPE_ID);
        ticketType.setSessionId(SESSION_ID);
        ticketType.setName("集成测试票种");
        ticketType.setPriceCent(10000);
        ticketType.setTotalStock(TOTAL_STOCK);
        ticketType.setSoldStock(0);
        ticketType.setLockedStock(0);
        ticketType.setPerUserLimit(1);
        ticketType.setTicketKind(2);
        ticketType.setStatus(1);
        ticketTypeMapper.insert(ticketType);
    }

    @Test
    @DisplayName("100 并发抢 10 张票：成功数 + 剩余库存 == 10，且库存绝不为负")
    void concurrentSubmitShouldNotOversell() throws Exception {
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch finishGate = new CountDownLatch(CONCURRENCY);
        AtomicInteger successCount = new AtomicInteger();
        AtomicInteger failCount = new AtomicInteger();

        ExecutorService pool = Executors.newFixedThreadPool(CONCURRENCY);
        try {
            for (int i = 0; i < CONCURRENCY; i++) {
                final long userId = 8000000000000000000L + i;
                pool.submit(() -> {
                    try {
                        // ⚠️ 所有线程在此等待，确保「真正同时起跑」，
                        // 而不是被线程池调度错开成顺序执行（那样就测不出竞争）
                        startGate.await();
                        reservationOrderService.submitReservation(
                                userId, SESSION_ID, TICKET_TYPE_ID, 1, "it-req-" + userId);
                        successCount.incrementAndGet();
                    } catch (Exception e) {
                        failCount.incrementAndGet();
                    } finally {
                        finishGate.countDown();
                    }
                });
            }

            // 开闸放行
            startGate.countDown();
            assertThat(finishGate.await(60, TimeUnit.SECONDS))
                    .as("所有线程应在 60 秒内完成")
                    .isTrue();
        } finally {
            pool.shutdownNow();
        }

        Object remainingRaw = redisTemplate.opsForValue().get(stockKey());
        int remaining = remainingRaw == null ? 0 : Integer.parseInt(remainingRaw.toString());

        System.out.printf("[并发抢票] 成功=%d, 失败=%d, Redis 剩余=%d%n",
                successCount.get(), failCount.get(), remaining);

        // ---------- 核心断言：不变量 ----------
        assertThat(successCount.get())
                .as("成功数不能超过库存（超卖的直接证据）")
                .isLessThanOrEqualTo(TOTAL_STOCK);
        assertThat(remaining)
                .as("Redis 库存绝不能为负")
                .isGreaterThanOrEqualTo(0);
        assertThat(successCount.get() + remaining)
                .as("成功数 + 剩余库存 必须恰好等于初始库存（守恒 → 不可能超卖）")
                .isEqualTo(TOTAL_STOCK);
    }
}
