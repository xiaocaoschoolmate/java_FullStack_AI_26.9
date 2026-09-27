package com.smartreserve.service;

import com.smartreserve.vo.reservation.WaitlistVO;

/**
 * 候补队列服务
 *
 * <p><b>【在业务链路中的位置和作用】</b></p>
 * <pre>
 *   抢票时库存不足（Redis Lua 返回 0）
 *     ↓
 *   【本服务】加入候补队列  joinWaitlist()
 *     ├─ DB：写 t_waitlist（status=1 排队中）
 *     └─ Redis：ZADD waitlist:{sid}:{ttid}  score=毫秒时间戳  member=userId
 *
 *   库存回补事件（用户取消 / 超时关闭 / 退款成功）
 *     ↓
 *   【本服务】递补队首  promoteNext()
 *     ├─ 加分布式锁 lock:waitlist:{sid}:{ttid}
 *     ├─ Redis：ZRANGE(0,0) 取队首 + ZREM 出队
 *     ├─ DB：CAS 更新候补记录 status 1→2（已递补待支付）
 *     ├─ Redis Lua：为新订单预扣库存
 *     └─ 返回 userId → 【由调用方创建订单】
 *
 *   ⚠️ 为什么「创建订单」不放在本服务里：
 *      本服务若依赖 ReservationOrderService 来创建订单，
 *      而 ReservationOrderService 又依赖本服务做递补，
 *      就会形成【循环依赖】—— Spring 启动时报
 *      "The dependencies of some of the beans in the application context form a cycle"。
 *      解法有两种：
 *        ① @Lazy 延迟注入（治标，掩盖了设计问题）；
 *        ② 【本项目】把编排职责上移：本服务只负责「队列操作 + 库存预扣」，
 *           由调用方（ReservationOrderService）决定「拿到 userId 后怎么建单」。
 *      方案 ② 的依赖方向是单向的：ReservationOrderService → WaitlistService，
 *      职责边界也更清晰 —— 候补服务不应该知道订单怎么创建。
 *</pre>
 *
 * <p><b>【涉及的技术原理】</b></p>
 * <ol>
 *   <li><b>为什么用 ZSet 而不是 List / DB 表</b>：
 *       <table border="1">
 *         <tr><th>方案</th><th>能否去重</th><th>取队首复杂度</th><th>并发安全</th></tr>
 *         <tr><td>Redis List（LPUSH/RPOP）</td><td>❌ 同一用户可重复入队</td>
 *             <td>O(1)</td><td>✅</td></tr>
 *         <tr><td>DB 表 {@code ORDER BY create_time LIMIT 1}</td><td>✅ 唯一索引</td>
 *             <td>O(logN) + <b>网络往返 + 行锁</b></td><td>⚠️ 需加锁</td></tr>
 *         <tr><td><b>Redis ZSet（本项目）</b></td><td>✅ member 天然唯一</td>
 *             <td>O(logN) 纯内存</td><td>✅ 配合锁</td></tr>
 *       </table>
 *       ZSet 的 {@code score} 存毫秒时间戳，既实现了「按加入时间排序」，
 *       又通过 member 唯一性实现了「防重复候补」。</li>
 *
 *   <li><b>⚠️ 为什么需要 {@code seq} 字段同时存在于 DB 和 Redis</b>：
 *       若 DB 用 {@code create_time}（秒级精度）排序，而 Redis 用毫秒时间戳，
 *       两者在同秒高并发下会得出<b>不同的顺序</b> ——
 *       表现为「DB 里排第 3 的人先被递补」，这是不可解释的行为。
 *       所以 DB 也存毫秒时间戳的 {@code seq}，保证两边排序完全一致。</li>
 *
 *   <li><b>为什么用「分布式锁 + 两步出队」而不是 {@code ZPOPMIN}</b>：
 *       {@code ZPOPMIN} 需要 Redis 5.0+，且它只能保证「出队」这一步原子，
 *       无法覆盖「出队 → 生成订单 → 预扣库存」这个完整业务动作。
 *       本项目用分布式锁把整个递补动作串行化，语义更强，
 *       且兼容 Redis 3.2（本机测试环境）。</li>
 * </ol>
 *
 * <p><b>【业务边界处理】</b></p>
 * <table border="1">
 *   <tr><th>边界场景</th><th>处理方式</th></tr>
 *   <tr><td><b>同一用户重复候补</b></td>
 *       <td>① DB 唯一索引 {@code uk_session_tt_user} 拦截；
 *           ② Redis ZSet 的 member 唯一，重复 ZADD 只更新 score 不新增</td></tr>
 *   <tr><td><b>候补过期后重新加入</b></td>
 *       <td>⚠️ 不能 INSERT 新行（会撞唯一索引）。
 *           应 <b>UPDATE 复用原行</b>：重置 status=1、seq=新时间戳</td></tr>
 *   <tr><td><b>递补用户不支付</b></td>
 *       <td>5 分钟后标记 status=4 已过期，<b>继续 ZRANGE 取下一位</b>，
 *           直到队列为空或库存耗尽</td></tr>
 *   <tr><td><b>递补时库存已被别人抢走</b></td>
 *       <td>递补前先做 Redis Lua 预扣，预扣失败说明库存已空 →
 *           停止递补，把候补记录退回 status=1（重新排队）</td></tr>
 *   <tr><td><b>Redis ZSet 数据丢失</b></td>
 *       <td>DB 表是权威数据源。对账任务检测到 ZSet 为空但 DB 有排队记录时，
 *           从 DB 重建 ZSet（{@code zAddBatch}）</td></tr>
 *   <tr><td><b>并发回补触发重复递补</b></td>
 *       <td>分布式锁 + 候补记录状态 CAS（{@code WHERE status = 1}）双重保护</td></tr>
 * </table>
 *
 * <p><b>【并发扩大 10 倍会先出什么问题】</b></p>
 * <ol>
 *   <li><b>分布式锁会成为最大瓶颈</b>。
 *       锁的粒度是 {@code (sessionId, ticketTypeId)}，
 *       同一个热门场次的所有递补请求都会串行化。
 *       若单次递补耗时 20ms（含 DB 写 + 通知），理论上限只有 <b>50 TPS</b>。
 *       <b>应对</b>：① 把锁粒度细化到 {@code (sessionId, ticketTypeId, 库存批次)}；
 *       ② 改用 {@code ZPOPMIN} 去掉锁，只对「生成订单」加乐观锁；
 *       ③ 把「通知推送」异步化，缩短锁持有时间。</li>
 *   <li><b>其次是 ZSet 的成员数量</b>。
 *       一个热门场次的候补队列可能有几十万人。
 *       ZSet 的 ZRANGE(0,0) 是 O(logN)，本身没问题，
 *       但 <b>ZSet 的内存占用 = 成员数 × (member + score) 约 100 字节</b>，
 *       10 万人约 10MB，可控；100 万人则 100MB，需要考虑分片或只保留前 N 位。</li>
 *   <li><b>再次是「递补通知」的发送</b>。
 *       一次库存回补可能触发连环递补（前 10 位都不支付），
 *       每位都要发短信。QPS 扩大 10 倍后短信成本会显著上升。
 *       <b>应对</b>：① 先发站内信（免费），用户点击后再发短信；
 *       ② 设置「同一用户 24 小时内最多收 N 条候补通知」的上限。</li>
 * </ol>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
public interface WaitlistService {

    /**
     * 加入候补队列。
     *
     * <p>⚠️ 前置条件：调用方已确认「库存不足」，且用户未超限购。</p>
     *
     * @param userId       用户 ID
     * @param sessionId    场次 ID
     * @param ticketTypeId 票种 ID
     * @return 候补记录 VO（含排队序号）
     */
    WaitlistVO joinWaitlist(Long userId, Long sessionId, Long ticketTypeId);

    /**
     * 退出候补队列。
     *
     * @param userId       用户 ID
     * @param sessionId    场次 ID
     * @param ticketTypeId 票种 ID
     */
    void quitWaitlist(Long userId, Long sessionId, Long ticketTypeId);

    /**
     * 查询候补状态。
     *
     * @param userId       用户 ID
     * @param sessionId    场次 ID
     * @param ticketTypeId 票种 ID
     * @return 候补记录 VO，未候补时返回 null
     */
    WaitlistVO getWaitlistStatus(Long userId, Long sessionId, Long ticketTypeId);

    /**
     * <b>递补下一位</b> —— 由库存回补事件触发（取消 / 超时 / 退款）。
     *
     * <p><b>⚠️ 本方法内部会循环递补</b>：若队首用户已被递补过、
     * 或库存预扣失败，会继续尝试下一位，直到成功或队列耗尽。</p>
     *
     * @param sessionId    场次 ID
     * @param ticketTypeId 票种 ID
     * @param quantity     本次可释放的名额数量
     * @return 递补成功的用户 ID，无人可递补时返回 null
     */
    Long promoteNext(Long sessionId, Long ticketTypeId, int quantity);

    /**
     * 处理递补超时（递补后未支付）。
     *
     * @param waitlistId 候补记录 ID
     * @return true 表示已过期并顺延下一位
     */
    boolean handlePromotionTimeout(Long waitlistId);

    /**
     * 从 DB 重建 Redis ZSet（Redis 数据丢失时使用）。
     *
     * @param sessionId    场次 ID
     * @param ticketTypeId 票种 ID
     * @return 重建的记录数
     */
    int rebuildQueueFromDb(Long sessionId, Long ticketTypeId);
}
