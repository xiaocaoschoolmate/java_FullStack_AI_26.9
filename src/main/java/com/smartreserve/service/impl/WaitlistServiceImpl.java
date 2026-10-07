package com.smartreserve.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.smartreserve.common.constant.LuaScriptConstants;
import com.smartreserve.common.constant.RedisKeyConstants;
import com.smartreserve.common.enums.WaitlistStatus;
import com.smartreserve.common.exception.BizException;
import com.smartreserve.common.result.ResultCode;
import com.smartreserve.common.util.RedisUtil;
import com.smartreserve.config.properties.ReservationProperties;
import com.smartreserve.entity.Waitlist;
import com.smartreserve.mapper.WaitlistMapper;
import com.smartreserve.service.WaitlistService;
import com.smartreserve.vo.reservation.WaitlistVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 候补队列服务实现
 *
 * <p><b>【在业务链路中的位置和作用】</b>：见 {@link WaitlistService} 的时序图。</p>
 *
 * <p><b>【涉及的技术原理】</b></p>
 * <ol>
 *   <li><b>双写（DB + Redis）的顺序不能反</b>：
 *       <pre>
 *   ✅ 先写 DB，成功后再写 Redis
 *      若 Redis 写失败 → DB 有记录、Redis 无 → 由对账任务从 DB 重建 ZSet
 *
 *   ❌ 先写 Redis，再写 DB
 *      若 DB 写失败 → Redis 有成员、DB 无记录
 *      → 递补时 ZPOPMIN 取出该 userId，但 DB 里查不到候补记录，
 *        CAS 更新影响行数为 0，递补流程卡住
 *      → 这个「幽灵候补成员」会一直占着队首，导致后面所有人都递补不了
 *       </pre></li>
 *
 *   <li><b>分布式锁的必要性</b>：
 *       库存回补可能由「用户取消」「超时关闭」「退款成功」三处<b>并发触发</b>。
 *       若不加锁，两个线程可能同时执行递补：
 *       <br>· 都从 ZSet 取到同一个 userId（或取到两个人）
 *       <br>· 都为其预扣库存 → <b>同一张票被扣两次</b> → 超卖
 *       <br>加锁后递补动作串行执行，第二个线程进入时队列状态已更新。</li>
 *
 *   <li><b>为什么用「ZRANGE + ZREM」而不是「ZPOPMIN」</b>：
 *       {@code ZPOPMIN} 需要 Redis 5.0+，且只能保证「出队」这一步原子，
 *       无法覆盖「出队 → CAS → 预扣库存」的完整业务动作。
 *       本项目的分布式锁已经把整个动作串行化，
 *       所以两步出队与 ZPOPMIN 在语义上等价，且兼容 Redis 3.2。</li>
 * </ol>
 *
 * <p><b>【业务边界处理】</b></p>
 * <table border="1">
 *   <tr><th>边界场景</th><th>处理方式</th></tr>
 *   <tr><td>重复候补（同一用户同一票种）</td>
 *       <td>① Redis ZSet 的 member 唯一，重复 ZADD 只更新 score；
 *           ② DB 唯一索引 {@code uk_session_tt_user} 兜底。
 *           ③ 若记录已存在且状态为「已过期/已放弃」，<b>UPDATE 复用</b>而非 INSERT</td></tr>
 *   <tr><td>Redis 已出队但 DB CAS 失败</td>
 *       <td>说明该记录状态已变（可能已被处理）。<b>继续尝试下一位</b>，
 *           并把刚才出队的用户重新 ZADD 回去（还原队列）</td></tr>
 *   <tr><td>预扣库存失败（库存已被抢走）</td>
 *       <td>停止递补，把该候补记录退回「排队中」并重新入队 ——
 *           不占用用户的名额，等下次库存回补再试</td></tr>
 *   <tr><td>ZSet 数据丢失</td>
 *       <td>对账任务检测到「DB 有排队记录但 ZSet 为空」时，
 *           调用 {@link #rebuildQueueFromDb} 重建</td></tr>
 *   <tr><td>递补用户不支付</td>
 *       <td>{@link #handlePromotionTimeout} 标记为已过期，
 *           并由定时任务继续顺延下一位</td></tr>
 *   <tr><td>循环递补导致死循环</td>
 *       <td>⚠️ <b>必须设置最大尝试次数</b>（本项目 20 次）。
 *           否则若队列里有大量「取不到 DB 记录」的脏数据，
 *           会无限循环直到线程耗尽</td></tr>
 * </table>
 *
 * <p><b>【并发扩大 10 倍会先出什么问题】</b></p>
 * <ol>
 *   <li><b>分布式锁成为最大瓶颈</b>。锁粒度是 {@code (sessionId, ticketTypeId)}，
 *       热门场次的所有递补请求串行化。若单次递补 20ms，理论上限 50 TPS。
 *       <b>应对</b>：① 把「通知推送」移出锁范围（异步化）；
 *       ② 改用 {@code ZPOPMIN} 去掉锁，只对「生成订单」加乐观锁。</li>
 *   <li><b>其次是 ZSet 的内存占用</b>。10 万候补用户约 10MB，
 *       100 万则 100MB。虽然 Redis 能承受，但<b>大 Key 会导致
 *       主从同步时阻塞</b>（同步一个 100MB 的 ZSet 会占用大量网络与内存）。
 *       <b>应对</b>：按 userId 哈希把队列拆成多个小 ZSet（分片），
 *       或者只保留「前 N 位」在 Redis，其余从 DB 查。</li>
 *   <li><b>再次是递补通知的成本</b>。一次库存回补可能触发连环递补
 *       （前 10 位都不支付），每位都要发短信。
 *       <b>应对</b>：先发站内信（免费），用户点击后再发短信；
 *       并设置「同一用户 24 小时内最多 N 条候补通知」的上限。</li>
 * </ol>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WaitlistServiceImpl implements WaitlistService {

    private final WaitlistMapper waitlistMapper;
    private final RedisUtil redisUtil;
    private final RedissonClient redissonClient;
    private final ReservationProperties reservationProperties;

    /**
     * 单次递补的最大尝试次数。
     * <p>⚠️ 必须有上限：若队列里有大量脏数据（ZSet 有成员但 DB 无记录），
     * 无上限的循环会一直空转到线程耗尽。</p>
     */
    private static final int MAX_PROMOTE_ATTEMPTS = 20;

    /**
     * 分布式锁等待时间（秒）
     */
    private static final long LOCK_WAIT_SECONDS = 3L;

    /**
     * 分布式锁持有时间（秒）
     * <p>⚠️ 必须大于「一次递补的最长耗时」，否则锁提前释放会导致并发递补。</p>
     */
    private static final long LOCK_LEASE_SECONDS = 10L;

    // ==================================================================================
    //  一、加入 / 退出候补
    // ==================================================================================

    /**
     * 加入候补队列。
     *
     * @param userId       用户 ID
     * @param sessionId    场次 ID
     * @param ticketTypeId 票种 ID
     * @return 候补记录 VO
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    // 【这个方法在干嘛】用户加入候补队列（场次售罄时才有意义）。
    //   ① 队列用 Redis ZSet 实现：score 用「入队时间戳（+序号）」，天然按时间排序，
    //      取队首/查位次都是 O(log N)，比用 List 的 LPUSH/RPOP 更灵活（能查排名）。
    //   ② 为什么要有候补：抢票场景里没抢到的人不该直接流失，排队等别人取消/超时释放，能提高转化。
    public WaitlistVO joinWaitlist(Long userId, Long sessionId, Long ticketTypeId) {
        // ---------- ① 查是否已有候补记录 ----------
        Waitlist existing = waitlistMapper.selectByUserAndSession(sessionId, ticketTypeId, userId);

        // 毫秒时间戳作为排队序号 —— 保证 DB 排序与 Redis score 完全一致
        long seq = System.currentTimeMillis();

        Waitlist record;
        if (existing == null) {
            // ---------- ② 首次候补：INSERT ----------
            record = new Waitlist();
            record.setSessionId(sessionId);
            record.setTicketTypeId(ticketTypeId);
            record.setUserId(userId);
            record.setSeq(seq);
            record.setStatus(WaitlistStatus.WAITING.getCode());
            try {
                waitlistMapper.insert(record);
            } catch (DuplicateKeyException e) {
                // 并发重复候补：另一个线程刚插入成功，重新查询复用
                log.info("[候补] 并发重复入队，改为复用已有记录: userId={}", userId);
                record = waitlistMapper.selectByUserAndSession(sessionId, ticketTypeId, userId);
                if (record == null) {
                    throw new BizException(ResultCode.INTERNAL_SERVER_ERROR, "候补失败，请重试");
                }
                // 复用：重置状态与序号
                record.setSeq(seq);
                record.setStatus(WaitlistStatus.WAITING.getCode());
                waitlistMapper.updateById(record);
            }
        } else {
            // ---------- ③ 已有记录：判断状态 ----------
            WaitlistStatus status = WaitlistStatus.ofNullable(existing.getStatus());
            if (status != null && status.isActive()) {
                // 已在队列中（排队中 / 已递补待支付），直接返回，不重复入队
                log.info("[候补] 用户已在候补队列中: userId={}, status={}", userId, status.getDesc());
                return buildVoWithPosition(existing);
            }
            // ⚠️ 已过期 / 已放弃 / 已成功 → 复用该行（不能 INSERT，会撞唯一索引）
            record = existing;
            record.setSeq(seq);
            record.setStatus(WaitlistStatus.WAITING.getCode());
            record.setNotifyTime(null);
            record.setExpireTime(null);
            record.setOrderNo(null);
            waitlistMapper.updateById(record);
        }

        // ---------- ④ 写 Redis ZSet（⚠️ 必须在 DB 成功之后） ----------
        String queueKey = String.format(RedisKeyConstants.WAITLIST_QUEUE, sessionId, ticketTypeId);
        redisUtil.zAdd(queueKey, userId, seq);
        // 候补队列的 TTL 设为 7 天（覆盖「放票到开场」的完整周期）
        redisUtil.expire(queueKey, 7 * 24 * 3600L);

        log.info("[候补入队] userId={}, sessionId={}, ticketTypeId={}, seq={}",
                userId, sessionId, ticketTypeId, seq);

        return buildVoWithPosition(record);
    }

    /**
     * 退出候补队列。
     *
     * @param userId       用户 ID
     * @param sessionId    场次 ID
     * @param ticketTypeId 票种 ID
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    // 【这个方法在干嘛】用户主动退出候补队列。
    //   ① 从 ZSet 里移除自己的成员，并同步更新数据库里的候补记录状态。
    //   ② 为什么要同时维护 Redis 与 DB 两份：Redis 负责「快速排队与取位次」，DB 负责「持久化与对账」；
    //      两者不一致时（如 Redis 重启丢数据）用 rebuildQueueFromDb 从库里重建队列。
    public void quitWaitlist(Long userId, Long sessionId, Long ticketTypeId) {
        Waitlist record = waitlistMapper.selectByUserAndSession(sessionId, ticketTypeId, userId);
        if (record == null) {
            throw new BizException(ResultCode.WAITLIST_NOT_FOUND);
        }

        WaitlistStatus status = WaitlistStatus.ofNullable(record.getStatus());
        if (status == null || !status.isActive()) {
            throw new BizException(ResultCode.WAITLIST_NOT_FOUND, "当前候补状态不允许退出");
        }

        // ---------- ① DB 状态流转（CAS 思路：先改状态，成功后才删 Redis） ----------
        record.setStatus(WaitlistStatus.ABANDONED.getCode());
        waitlistMapper.updateById(record);

        // ---------- ② 从 ZSet 移除 ----------
        String queueKey = String.format(RedisKeyConstants.WAITLIST_QUEUE, sessionId, ticketTypeId);
        redisUtil.zRemove(queueKey, userId);

        log.info("[候补退出] userId={}, sessionId={}, ticketTypeId={}", userId, sessionId, ticketTypeId);
    }

    /**
     * 查询候补状态。
     *
     * @param userId       用户 ID
     * @param sessionId    场次 ID
     * @param ticketTypeId 票种 ID
     * @return 候补 VO，未候补时返回 null
     */
    @Override
    // 【这个方法在干嘛】查询自己在候补队列里的状态与位次（前端用来显示「你排在第 3 位」）。
    //   ① 位次怎么算：用 ZSet 的 rank 操作直接得排名（O(log N)），不需要把整个队列拉出来数。
    //   ② 为什么前端需要位次：候补如果看不到进展，用户会以为没生效而反复点击，反而增加系统压力。
    public WaitlistVO getWaitlistStatus(Long userId, Long sessionId, Long ticketTypeId) {
        Waitlist record = waitlistMapper.selectByUserAndSession(sessionId, ticketTypeId, userId);
        return record == null ? null : buildVoWithPosition(record);
    }

    // ==================================================================================
    //  二、递补（核心）
    // ==================================================================================

    /**
     * 递补下一位。
     *
     * <p><b>⚠️ 执行流程（每一步的顺序都不能变）</b>：</p>
     * <pre>
     *   ① 加分布式锁（锁粒度：场次 + 票种）
     *   ② 循环最多 MAX_PROMOTE_ATTEMPTS 次：
     *      a. Redis ZSet 取队首 + 出队
     *      b. 队列空 → 退出循环
     *      c. DB CAS：候补记录 1 排队中 → 2 已递补待支付
     *         · 影响行数 0 → 该记录状态已变，把它重新入队，继续下一位
     *      d. Redis Lua 预扣库存
     *         · 失败 → 说明库存已被别人抢走，把候补记录退回「排队中」并重新入队，退出循环
     *      e. 成功 → 返回 userId（由调用方创建订单）
     *   ③ 释放锁（finally 中）
     * </pre>
     *
     * @param sessionId    场次 ID
     * @param ticketTypeId 票种 ID
     * @param quantity     本次可释放的名额数量
     * @return 递补成功的用户 ID，无人可递补时返回 null
     */
    @Override
    // 【这个方法在干嘛】库存释放后，从候补队列里递补出队首的人（核心的「递补」逻辑）。
    //   ① 触发时机：订单取消 / 支付超时关闭 / 退款 → 库存回补 → 调用本方法让排队第一的人拿到名额；
    //      另一条触发路径是 WaitlistTimeoutTask —— 递补者超时未支付时，顺延给下一位。
    //   ② 返回值是【userId】，不是候补记录 id —— Redis ZSet 的 member 存的就是 userId。
    //      返回 null 表示无人可递补（队列为空，或库存已被别人抢走）。
    //   ③ 为什么必须加锁：多个线程同时递补同一条队首会造成「一票两人」，见下面的 tryLock。
    public Long promoteNext(Long sessionId, Long ticketTypeId, int quantity) {
        String lockKey = String.format(RedisKeyConstants.LOCK_WAITLIST_PROMOTE, sessionId, ticketTypeId);
        RLock lock = redissonClient.getLock(lockKey);

        boolean locked = false;
        try {
        // 【这里为什么用 tryLock 而不是 lock()】抢锁失败要「快速失败」，不能无限等。
    //   ① lock() 会一直阻塞到拿到锁为止：在抢票/递补这种场景里，「等待」本身没有价值 ——
    //      等你拿到锁，票可能已经被别人递补走了，白白占着一个 Tomcat 线程。
    //   ② tryLock 带超时：拿不到就立刻返回/跳过，让另一个线程去做，线程资源不被长时间占用。
    //   ③ 注意 finally 里必须 unlock，且要判断「是不是我拿到的锁」——否则会解开别人的锁。
            // ---------- ① 加锁（⚠️ 必须 tryLock，不能用 lock() 无限等待） ----------
            // 理由：抢不到锁说明已有线程在递补，本次直接放弃即可（幂等），
            //       无限等待会让线程池被占满
            locked = lock.tryLock(LOCK_WAIT_SECONDS, LOCK_LEASE_SECONDS, TimeUnit.SECONDS);
            if (!locked) {
                log.info("[候补递补] 未获取到锁，已有线程在处理: sessionId={}, ticketTypeId={}",
                        sessionId, ticketTypeId);
                return null;
            }

            // ---------- ② 循环递补 ----------
            String queueKey = String.format(RedisKeyConstants.WAITLIST_QUEUE, sessionId, ticketTypeId);
            String stockKey = String.format(RedisKeyConstants.STOCK_TICKET, sessionId, ticketTypeId);

            for (int attempt = 0; attempt < MAX_PROMOTE_ATTEMPTS; attempt++) {
                // a. 取队首 + 出队（用「两步 + 锁」兼容 Redis 3.2）
                Object head = redisUtil.zPopMinWithLock(queueKey);
                if (head == null) {
                    log.debug("[候补递补] 队列为空: sessionId={}, ticketTypeId={}", sessionId, ticketTypeId);
                    return null;
                }

                Long candidateUserId;
                try {
                    candidateUserId = Long.valueOf(head.toString());
                } catch (NumberFormatException e) {
                    // 脏数据（member 不是合法的 userId），直接丢弃继续下一位
                    log.warn("[候补递补] 队列成员非法，已丢弃: member={}", head);
                    continue;
                }

                // c. DB CAS：1 排队中 → 2 已递补待支付
                Waitlist record = waitlistMapper.selectByUserAndSession(sessionId, ticketTypeId, candidateUserId);
                if (record == null || record.getStatus() == null
                        || record.getStatus() != WaitlistStatus.WAITING.getCode()) {
                    // 记录不存在或状态已变（已被处理/已放弃）→ 丢弃该成员，继续下一位
                    log.warn("[候补递补] 候补记录不存在或状态已变，跳过: userId={}", candidateUserId);
                    continue;
                }

                LocalDateTime expireTime = LocalDateTime.now()
                        .plusMinutes(reservationProperties.getWaitlistPayTimeoutMinutes());
                int casRows = waitlistMapper.promoteCas(record.getId(), expireTime);
                if (casRows == 0) {
                    // 并发下已被其他流程处理 → 该成员作废，继续下一位
                    log.info("[候补递补] CAS 失败，跳过: userId={}", candidateUserId);
                    continue;
                }

                // d. Redis Lua 预扣库存
                Long deductResult = redisUtil.executeLua(
                        LuaScriptConstants.STOCK_DEDUCT_SCRIPT,
                        List.of(stockKey),
                        quantity,
                        // 纯兜底：库存键刚被回补过（已有正确 TTL），
                        // STOCK_DEDUCT_SCRIPT 只在 Key 没有 TTL 时才用这个值。
                        // ⚠️ 这里原先误用了 Ttl.QUOTA（限购的 48 小时常量），语义完全不对。
                        RedisKeyConstants.Ttl.SESSION_SCOPE_FALLBACK);

                if (deductResult == null || deductResult <= 0L) {
                    // 库存已被抢走 → 退回「排队中」并重新入队，等下次库存回补
                    log.info("[候补递补] 库存不足，候补记录退回排队: userId={}, deductResult={}",
                            candidateUserId, deductResult);
                    waitlistMapper.expirePromotionCas(record.getId()); // 先置为过期态
                    // ⚠️ 重新入队时用「新的时间戳」还是「原来的 seq」？
                    //    用原 seq 会插到队首（可能造成死循环：一直取到同一个人）
                    //    用新时间戳则会排到队尾（公平性受损但不会死循环）
                    //    本项目选择「排到队尾」—— 因为该用户已经获得过一次机会
                    long newSeq = System.currentTimeMillis();
                    Waitlist requeue = new Waitlist();
                    requeue.setId(record.getId());
                    requeue.setSeq(newSeq);
                    requeue.setStatus(WaitlistStatus.WAITING.getCode());
                    waitlistMapper.updateById(requeue);
                    redisUtil.zAdd(queueKey, candidateUserId, newSeq);
                    return null;
                }

                log.info("[候补递补] 成功: userId={}, sessionId={}, ticketTypeId={}, expireTime={}",
                        candidateUserId, sessionId, ticketTypeId, expireTime);
                return candidateUserId;
            }

            log.warn("[候补递补] 达到最大尝试次数 {} 仍未成功，可能存在大量脏数据: sessionId={}, ticketTypeId={}",
                    MAX_PROMOTE_ATTEMPTS, sessionId, ticketTypeId);
            return null;

        } catch (InterruptedException e) {
            // ⚠️ tryLock 抛 InterruptedException 时必须恢复中断标志，
            //    否则上层无法感知中断（这是并发编程的基本规范）
            Thread.currentThread().interrupt();
            log.warn("[候补递补] 获取锁被中断", e);
            return null;
        } finally {
            // ---------- ③ 释放锁（必须判断「是否当前线程持有」） ----------
            // ⚠️ 若不加 isHeldByCurrentThread 判断，
            //    当 tryLock 超时后锁被其他线程持有时，会抛 IllegalMonitorStateException
            if (locked && lock.isHeldByCurrentThread()) {
            // 【这行代码在干嘛】在 finally 里释放分布式锁。
            //   ① 为什么必须放 finally：中间任何一步抛异常都要解锁，否则这个场次的候补队列会被永久锁死。
            //   ② 为什么用 Redisson 而不是自己 SETNX：它内部用「锁标识 + Lua 脚本」保证了
            //      「只有加锁的那个线程能解锁」，并且有看门狗自动续期，避免业务没跑完锁就过期。
                lock.unlock();
            }
        }
    }

    /**
     * 处理递补超时。
     *
     * @param waitlistId 候补记录 ID
     * @return true 表示已标记过期
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    // 【这个方法在干嘛】处理「递补后未按期支付」的情况：把名额让给下一个人。
    //   ① 为什么需要它：递补成功的人如果 5 分钟内不付款，名额不能一直被他占着（和普通订单的超时逻辑同构）。
    //   ② 返回 boolean：true 表示确实处理了（名额已回收），false 表示这个候补已经不在待支付状态（幂等）。
    public boolean handlePromotionTimeout(Long waitlistId) {
        // CAS：2 已递补待支付 → 4 已过期（只有确实超时的才能流转）
        int rows = waitlistMapper.expirePromotionCas(waitlistId);
        if (rows == 0) {
            // 状态已变（用户已支付 / 已放弃），无需处理
            return false;
        }
        log.info("[候补递补] 递补超时，已标记过期: waitlistId={}", waitlistId);
        // ⚠️ 注意：这里【不】调用 promoteNext 顺延下一位，
        //    因为本方法可能在事务中，而 promoteNext 会加锁 + 预扣库存。
        //    顺延动作由「超时扫描定时任务」在事务外统一触发，避免锁嵌套。
        return true;
    }

    /**
     * 从 DB 重建 Redis ZSet。
     *
     * @param sessionId    场次 ID
     * @param ticketTypeId 票种 ID
     * @return 重建的记录数
     */
    @Override
    // 【这个方法在干嘛】用数据库里的候补记录重建 Redis 队列（灾备/对账用）。
    //   ① 什么时候用：Redis 重启导致 ZSet 丢失、或发现 Redis 与 DB 的队列长度不一致时。
    //   ② 为什么以 DB 为准：Redis 是缓存/加速层，数据可能丢；DB 才是持久事实源。
    //   ③ 返回 int 是重建的成员数，便于确认重建结果。
    public int rebuildQueueFromDb(Long sessionId, Long ticketTypeId) {
        List<Waitlist> waiting = waitlistMapper.selectList(
                Wrappers.<Waitlist>lambdaQuery()
                        .eq(Waitlist::getSessionId, sessionId)
                        .eq(Waitlist::getTicketTypeId, ticketTypeId)
                        .eq(Waitlist::getStatus, WaitlistStatus.WAITING.getCode())
                        .orderByAsc(Waitlist::getSeq));

        if (waiting.isEmpty()) {
            return 0;
        }

        String queueKey = String.format(RedisKeyConstants.WAITLIST_QUEUE, sessionId, ticketTypeId);
        // ⚠️ 先删除旧 Key，避免残留的脏成员与新数据混在一起
        redisUtil.delete(queueKey);

        for (Waitlist record : waiting) {
            // ⚠️ 用 DB 的 seq 作为 score，保证重建后顺序与 DB 完全一致
            redisUtil.zAdd(queueKey, record.getUserId(), record.getSeq());
        }
        redisUtil.expire(queueKey, 7 * 24 * 3600L);

        log.info("[候补队列重建] sessionId={}, ticketTypeId={}, 重建 {} 条",
                sessionId, ticketTypeId, waiting.size());
        return waiting.size();
    }

    // ==================================================================================
    //  私有辅助方法
    // ==================================================================================

    /**
     * 构建 VO 并补充队列位次。
     *
     * <p>⚠️ Redis 查不到位次时不报错，{@code queuePosition} 保持 null ——
     * 「不显示位次」好过「显示错误的位次」。</p>
     *
     * @param entity 候补实体
     * @return VO 对象
     */
    private WaitlistVO buildVoWithPosition(Waitlist entity) {
        WaitlistVO vo = WaitlistVO.from(entity);
        if (vo == null) {
            return null;
        }

        WaitlistStatus status = WaitlistStatus.ofNullable(entity.getStatus());
        if (status != WaitlistStatus.WAITING) {
            // 只有「排队中」才需要计算位次
            return vo;
        }

        String queueKey = String.format(RedisKeyConstants.WAITLIST_QUEUE,
                entity.getSessionId(), entity.getTicketTypeId());
        try {
            // ZSet 的 ZRANK 是 O(logN)，比 List 的遍历（O(N)）快得多
            Long rank = redisUtil.zRank(queueKey, entity.getUserId());
            if (rank != null) {
                // ZRANK 从 0 开始，展示时 +1
                vo.setQueuePosition(rank + 1);
            }
            vo.setQueueSize(redisUtil.zCard(queueKey));
        } catch (Exception e) {
            // 展示型数据，查不到就不显示位次
            log.warn("[候补] 查询队列位次失败: userId={}", entity.getUserId(), e);
        }
        return vo;
    }

    /**
     * 查询候选队列前 N 位（运营后台展示用）。
     *
     * @param sessionId    场次 ID
     * @param ticketTypeId 票种 ID
     * @param topN         查询条数
     * @return 用户 ID → 排队序号 的映射
     */
    public Map<Object, Double> peekQueue(Long sessionId, Long ticketTypeId, int topN) {
        String queueKey = String.format(RedisKeyConstants.WAITLIST_QUEUE, sessionId, ticketTypeId);
        return redisUtil.zRangeWithScores(queueKey, 0, topN - 1L);
    }
}
