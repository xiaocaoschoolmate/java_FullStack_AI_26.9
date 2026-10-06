package com.smartreserve.task;

import com.smartreserve.entity.Waitlist;
import com.smartreserve.mapper.WaitlistMapper;
import com.smartreserve.service.WaitlistService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 候补递补超时兜底任务
 *
 * <p><b>【在业务链路中的位置和作用】</b></p>
 * <pre>
 *   库存回补（用户取消 / 订单超时 / 退款）
 *     ↓
 *   WaitlistService.promoteNext()   递补队首 → 该用户 status=2「已递补待支付」
 *     ↓                             同时写入 expire_time = NOW() + 5 分钟
 *   ┌─────────────────────────────────────────────────────┐
 *   │ 用户 5 分钟内支付 → 候补 status=3 已成功（正常路径）  │
 *   │ 用户没支付        → 【本任务】回收名额并顺延下一位      │
 *   └─────────────────────────────────────────────────────┘
 *
 *   每 60 秒执行一次：
 *     ① selectExpiredPromotions()   查 status=2 且 expire_time &lt; NOW() 的记录
 *     ② handlePromotionTimeout(id)  CAS 2 → 4「已过期」（幂等闸门）
 *     ③ promoteNext(sid, ttid, 1)   把名额顺延给下一位
 * </pre>
 *
 * <p><b>【为什么需要本任务 —— 零件早已齐备，只缺这根「线」】</b></p>
 * <p>本缺口不是「功能没写」，而是<b>写了却没接上</b>：</p>
 * <table border="1">
 *   <tr><th>零件</th><th>位置</th><th>缺口修复前的状态</th></tr>
 *   <tr><td>{@code selectExpiredPromotions()}</td><td>{@code WaitlistMapper}</td>
 *       <td>已实现，注释写着「定时兜底任务使用」—— <b>但 0 调用</b></td></tr>
 *   <tr><td>{@code handlePromotionTimeout()}</td><td>{@code WaitlistServiceImpl}</td>
 *       <td>已实现 CAS 2→4，<b>但 0 调用</b></td></tr>
 *   <tr><td>{@code promoteNext()}</td><td>{@code WaitlistServiceImpl}</td>
 *       <td>已实现（分布式锁 + 循环递补），仅被订单超时链路调用</td></tr>
 *   <tr><td>{@code waitlistPayTimeoutMinutes}</td><td>{@code ReservationProperties}</td>
 *       <td>配置项已就绪，默认 5 分钟</td></tr>
 * </table>
 * <p>后果：递补用户不支付时，名额<b>永远挂在他名下</b>，
 * 后面排队的人<b>永远等不到</b> —— 而且没有任何告警，属于静默失效。</p>
 *
 * <p><b>【⚠️ 为什么「标记过期」与「顺延」必须分两步、且顺延在事务外】</b></p>
 * <ol>
 *   <li>{@code handlePromotionTimeout} 标注了 {@code @Transactional}，
 *       它只做一件事：把 {@code status} 从 2 改成 4。</li>
 *   <li>{@code promoteNext} 会<b>加分布式锁 + 预扣 Redis 库存</b>，
 *       属于「重操作」，且锁的持有时间应当尽量短。</li>
 *   <li>若把顺延塞进 {@code handlePromotionTimeout} 的事务里，
 *       锁的持有时间会覆盖整个事务周期 → <b>锁嵌套 + 长事务</b>，
 *       在高并发下会直接拖垮该场次的递补吞吐。</li>
 *   <li>因此：第 ② 步返回后事务已提交，第 ③ 步在<b>事务外</b>独立执行。
 *       这正是 {@code handlePromotionTimeout} 注释里写明「顺延动作由超时扫描定时任务触发」的原因。</li>
 * </ol>
 *
 * <p><b>【并发保障：为什么多实例同时跑也不会重复顺延】</b></p>
 * <table border="1">
 *   <tr><th>风险</th><th>保障机制</th></tr>
 *   <tr><td><b>同一条记录被两个实例同时处理</b></td>
 *       <td>{@code expirePromotionCas} 的 WHERE 是
 *           {@code id=? AND status=2 AND expire_time < NOW()} ——
 *           两个实例并发时只有一个能改成 4，另一个影响行数为 0 → 直接跳过，不做顺延</td></tr>
 *   <tr><td><b>顺延动作本身并发</b></td>
 *       <td>{@code promoteNext} 内部有分布式锁 {@code lock:waitlist:{sid}:{ttid}}，
 *           抢不到锁的直接返回（幂等）；且递补时还有 CAS {@code status=1} 兜底</td></tr>
 *   <tr><td><b>用户恰好在扫描瞬间完成支付</b></td>
 *       <td>支付会把 {@code status} 改成 3 → CAS 条件不满足 → 不会误判过期</td></tr>
 * </table>
 *
 * <p><b>【为什么用 60 秒而不是 5 分钟】</b>：
 * 与 {@code OrderTimeoutFallbackTask} 保持一致。候补用户已经排过一次队了，
 * 名额回收越慢，后面排队的人等待越久；60 秒的粒度对 DB 压力可以忽略
 * （查询走 {@code idx_session_tt_status_seq} 索引，且带 LIMIT）。</p>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class WaitlistTimeoutTask {

    private final WaitlistMapper waitlistMapper;
    private final WaitlistService waitlistService;

    /**
     * 单批处理条数。
     * <p>⚠️ 每条都要走「CAS + 分布式锁 + Redis 预扣」，必须限制批量避免长时间占用资源。</p>
     */
    private static final int BATCH_SIZE = 200;

    /**
     * 每次顺延的名额数。
     * <p>候补按「1 个名额」排队（{@code joinWaitlist} 没有 quantity 参数），
     * 因此回收一条过期记录就顺延 1 位。</p>
     */
    private static final int PROMOTE_QUANTITY = 1;

    /**
     * 扫描并回收「递补后超时未支付」的候补记录，把名额顺延给下一位。
     */
    @Scheduled(fixedDelay = 60_000L, initialDelay = 30_000L)
    public void scanExpiredPromotions() {
        List<Waitlist> expiredList;
        try {
            expiredList = waitlistMapper.selectExpiredPromotions(BATCH_SIZE);
        } catch (Exception e) {
            log.error("[候补超时] 查询超时递补记录失败", e);
            return;
        }

        if (expiredList.isEmpty()) {
            return;
        }

        log.info("[候补超时] 发现 {} 条递补后超时未支付的记录", expiredList.size());

        int expiredCount = 0;
        int promotedCount = 0;
        for (Waitlist waitlist : expiredList) {
            try {
                // ---------- ① 标记过期（CAS 2 → 4，幂等闸门） ----------
                // 返回 false 说明状态已变（用户已支付 / 已放弃）→ 跳过，不做顺延
                boolean handled = waitlistService.handlePromotionTimeout(waitlist.getId());
                if (!handled) {
                    continue;
                }
                expiredCount++;

                // ---------- ② 顺延下一位（⚠️ 必须在事务外） ----------
                // handlePromotionTimeout 的事务已在上一步提交，此处独立执行，
                // 避免「事务持有分布式锁」导致的锁嵌套与长事务。
                Long nextUserId = waitlistService.promoteNext(
                        waitlist.getSessionId(), waitlist.getTicketTypeId(), PROMOTE_QUANTITY);

                if (nextUserId != null) {
                    promotedCount++;
                    // TODO(W2): 推送站内信 / 短信通知「你已被递补，请在 5 分钟内完成支付」
                    log.info("[候补超时] 名额已顺延: sessionId={}, ticketTypeId={}, nextUserId={}",
                            waitlist.getSessionId(), waitlist.getTicketTypeId(), nextUserId);
                } else {
                    // 队列为空（没人再等）或库存已被抢走 —— 都属于正常情况，不是异常
                    log.info("[候补超时] 无可顺延对象（队列为空或库存已空）: sessionId={}, ticketTypeId={}",
                            waitlist.getSessionId(), waitlist.getTicketTypeId());
                }
            } catch (Exception e) {
                // ⚠️ 单条失败不能影响整批 —— 剩余记录留到下一轮
                log.error("[候补超时] 处理单条记录失败，继续处理下一个: waitlistId={}",
                        waitlist.getId(), e);
            }
        }

        log.info("[候补超时] 本轮完成：过期 {} 条，成功顺延 {} 位（总 {} 条）",
                expiredCount, promotedCount, expiredList.size());
    }
}
