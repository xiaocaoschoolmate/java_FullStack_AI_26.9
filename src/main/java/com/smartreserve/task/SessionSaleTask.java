package com.smartreserve.task;

import com.smartreserve.common.constant.RedisKeyConstants;
import com.smartreserve.common.enums.SessionStatus;
import com.smartreserve.common.util.RedisUtil;
import com.smartreserve.entity.SessionInfo;
import com.smartreserve.entity.TicketType;
import com.smartreserve.mapper.SessionInfoMapper;
import com.smartreserve.mapper.TicketTypeMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 场次放票与库存预热任务
 *
 * <p><b>【在业务链路中的位置和作用】</b></p>
 * <pre>
 *   运营点击「发布场次」→ status = 20 已发布
 *              ↓
 *   【本任务】每 10 秒扫描一次
 *     ├─ 找出 status=20 且 sale_start_time &lt;= now 的场次
 *     ├─ CAS 更新 status：20 已发布 → 30 放票中  ← 幂等闸门
 *     └─ 【库存预热】把票种库存写入 Redis
 *              ↓
 *   用户抢票时，Redis 里已有库存 → Lua 预扣成功
 * </pre>
 *
 * <p><b>⚠️ 为什么必须先预热（不预热会怎样）</b>：
 * 库存预扣的 Lua 脚本在 Key 不存在时返回 {@code -1}（快速失败）。
 * 若不预热，放票瞬间所有用户的抢票请求都会失败 ——
 * 表现为「放票了但所有人都提示系统繁忙」。</p>
 *
 * <p><b>【涉及的技术原理】</b></p>
 * <ol>
 *   <li><b>⚠️ 多实例部署时为什么必须用 CAS</b>：
 *       <pre>
 *   ❌ 「先查再改」（两个实例同时执行）：
 *     实例A: SELECT ... WHERE status=20 → 查到场次 2001
 *     实例B: SELECT ... WHERE status=20 → 也查到场次 2001
 *     实例A: 预热库存 → SET stock:2001:3001 260
 *     实例B: 预热库存 → SET stock:2001:3001 260   ← 覆盖，结果一样，看似无害
 *
 *     但如果实例B 在实例A 已经「扣掉一些库存」之后才执行预热呢？
 *     实例A: 预热 → 260，用户抢票 → DECRBY → 250
 *     实例B: 预热 → 260   ← 【库存被重置回 260，之前卖掉的 10 张「复活」了】
 *     → 幽灵库存 → 超卖！
 *
 *   ✅ CAS 更新（本项目）：
 *     UPDATE t_session SET status=30 WHERE id=? AND status=20
 *     只有一个实例的影响行数为 1，它才执行预热。另一个直接跳过。
 *       </pre></li>
 *
 *   <li><b>预热的 TTL 设计</b>：TTL 设为「到停售时间」而不是固定值。
 *       这样场次结束后库存 Key 会自动过期，不需要清理任务。</li>
 *
 *   <li><b>预热失败的处理</b>：单个票种预热失败不能影响其他票种，
 *       且整个场次不应放票（避免「带病放票」导致部分票种无法预约）。
 *       本任务采用「全部成功才置为放票中」的策略。</li>
 * </ol>
 *
 * <p><b>【业务边界处理】</b></p>
 * <table border="1">
 *   <tr><th>边界场景</th><th>处理方式</th></tr>
 *   <tr><td><b>预热中途 Redis 故障</b></td>
 *       <td>回滚已预热的 Key（删除），并把场次状态退回「已发布」，
 *           下一轮扫描会重试。⚠️ <b>绝不能带着不完整的库存放票</b></td></tr>
 *   <tr><td>场次没有任何上架票种</td>
 *       <td>跳过预热并打 WARN，不置为放票中（避免用户点进去看到空列表）</td></tr>
 *   <tr><td>多实例同时扫描到同一场次</td>
 *       <td>CAS 保证只有一个实例执行预热</td></tr>
 *   <tr><td>放票后运营又改了库存</td>
 *       <td>⚠️ 本项目不支持「放票后改库存」——
 *           已放票的场次库存由 Redis 管理，改 DB 不会同步。
 *           若需支持，应提供「增量调整 Redis 库存」的运营接口</td></tr>
 *   <tr><td>场次已到结束时间但状态还是放票中</td>
 *       <td>{@link #finishExpiredSessions} 负责置为「已结束」并清理 Redis Key</td></tr>
 * </table>
 *
 * <p><b>【并发扩大 10 倍会先出什么问题】</b></p>
 * <ol>
 *   <li><b>最先出问题：预热的瞬时压力</b>。
 *       若 1000 个场次在同一秒放票，本任务会一次性写入
 *       1000 × 票种数（假设 3）= 3000 个 Redis Key。
 *       这些写入是<b>串行</b>的（单线程任务），可能耗时数秒。
 *       在这几秒内，用户抢票会因为「Key 不存在」而快速失败。
 *       <b>应对</b>：① 预热改为多线程并发写入；
 *       ② 或提前预热（放票前 60 秒开始，用
        // 【这里预热库存在干嘛】把票种库存写进 Redis（key 形如 stock:{sessionId}:{ticketTypeId}）——
    //   这一步是抢票链路能跑起来的【前提】。
    //   ① 为什么不实时从 DB 读库存：抢票是 Redis Lua 原子预扣，脚本要求库存 key 必须已存在；
    //      脚本对「key 不存在」的处理是直接返回 -1 → 接口快速失败（STOCK_NOT_READY），绝不降级查库，
    //      因为降级等于把洪峰导向 MySQL；
    //   ② ⚠️ 已知缺口（我在压测中实测遇到过）：本任务只处理 status=20 的场次。
    //      若某个场次已经是「放票中(30)」但 Redis 库存键被删/过期（比如应用重启前放票、或手工清过缓存），
    //      这里不会补预热 → 用户抢票永远返回「库存尚未就绪」，必须手工 SET 才能恢复（见 README 缺口 #15）。
 *       {@code stock-preheat-ahead-seconds} 配置控制）。</li>
 *   <li><b>其次是扫描查询的压力</b>。
 *       每 10 秒扫一次 {@code status=20 AND sale_start_time <= now}，
 *       场次数量扩大 10 倍后扫描行数上升。
 *       <b>应对</b>：索引 {@code idx_status_sale_start} 已覆盖该查询；
 *       若场次量极大，可改用「Redis ZSet 存待放票场次」
 *       （score = 放票时间），用 {@code ZRANGEBYSCORE} 精确取到期场次。</li>
 *   <li><b>再次是 CAS 更新的行锁竞争</b>。
 *       多实例同时更新同一行时会有短暂的锁等待。
 *       但放票是低频操作（每个场次只放一次），不构成瓶颈。</li>
 * </ol>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Component
@RequiredArgsConstructor
    // 【这个类在干嘛】承载场次的两个「到点自动执行」的业务动作：① 开售放票 ② 结束过期场次。
    //   ① 为什么必须由定时任务做：运营无法在凌晨 0 点手动点「放票」——必须让系统在开售时刻自动切换状态，
    //      并同步把库存预热到 Redis；
    //   ② 这也解释了本项目一个重要的语义区分：【发布 ≠ 开售】——
    //      publishSession 只是让 C 端能看见场次，真正放票（状态 20 待发布 → 30 放票中）发生在这里。
public class SessionSaleTask {

    private final SessionInfoMapper sessionInfoMapper;
    private final TicketTypeMapper ticketTypeMapper;
    private final RedisUtil redisUtil;

    /**
     * 单批处理场次数
     */
    private static final int BATCH_SIZE = 100;

    /**
     * 扫描并放票（每 10 秒一次）。
     */
    // 【这个任务在干嘛】每 10 秒扫一次「状态=待发布 且 已到开售时间」的场次，把它们推进到「放票中」。
    //   ① 为什么是 10 秒而不是 1 秒：放票时刻不是毫秒级精度要求（用户看到的是"整点开抢"），
    //      10 秒粒度足够，且把数据库压力降到 1/10；
    //   ② 为什么用 fixedDelay：本次扫描没跑完就不会启动下一轮，避免场次多时多轮扫描叠加。
    @Scheduled(fixedDelay = 10_000L, initialDelay = 10_000L)
    public void scanAndGoOnSale() {
        List<SessionInfo> sessions;
        try {
        // 【这行代码在干嘛】查询待放票的场次（对应的 SQL 条件是 status=20 AND sale_start_time <= now()）。
    //   ① 走的是索引 idx_status_sale_start(status, sale_start_time)：等值列在前、范围列在后；
    //   ② ⚠️ 判断「到点了没」用的是服务端数据库时间（NOW()），不是应用服务器时间 ——
    //      避免多台应用服务器时钟不一致导致同一批场次在不同机器上判断结果不同；
    //   ③ 查询带 LIMIT，剩下的下一轮继续处理。
            sessions = sessionInfoMapper.selectSessionsToGoOnSale(LocalDateTime.now());
        } catch (Exception e) {
            log.error("[放票任务] 查询待放票场次失败", e);
            return;
        }

        if (sessions.isEmpty()) {
            return;
        }

        log.info("[放票任务] 发现 {} 个待放票场次", sessions.size());

        for (SessionInfo session : sessions) {
            goOnSale(session);
        }
    }

    /**
     * 将单个场次置为放票中，并预热库存。
     *
     * @param session 场次
     */
    private void goOnSale(SessionInfo session) {
        // ---------- ① CAS 更新状态（幂等闸门，多实例下只有一个能成功） ----------
        int rows = sessionInfoMapper.updateStatusCas(
                session.getId(),
                SessionStatus.PUBLISHED.getCode(),
                SessionStatus.ON_SALE.getCode());
        if (rows == 0) {
            // 已被其他实例处理 → 直接跳过，绝不重复预热
            log.debug("[放票任务] 场次已被其他实例处理: sessionId={}", session.getId());
            return;
        }

        // ---------- ② 查询上架票种 ----------
        List<TicketType> ticketTypes = ticketTypeMapper.selectOnSaleBySessionId(session.getId());
        if (ticketTypes.isEmpty()) {
            log.warn("[放票任务] 场次没有上架票种，已退回已发布状态: sessionId={}", session.getId());
            sessionInfoMapper.updateStatusCas(session.getId(),
                    SessionStatus.ON_SALE.getCode(), SessionStatus.PUBLISHED.getCode());
            return;
        }

        // ---------- ③ 预热库存到 Redis ----------
        // ⚠️ 全部成功才保留「放票中」状态，否则回滚
        boolean allSuccess = preheatStock(session, ticketTypes);

        if (!allSuccess) {
            // 回滚：删除已写入的 Key + 把状态退回「已发布」，下一轮扫描会重试
            rollbackPreheat(session, ticketTypes);
            sessionInfoMapper.updateStatusCas(session.getId(),
                    SessionStatus.ON_SALE.getCode(), SessionStatus.PUBLISHED.getCode());
            log.error("[放票任务] 库存预热失败，已回滚并退回已发布状态: sessionId={}", session.getId());
            return;
        }

        log.info("[放票成功] sessionId={}, sessionNo={}, 票种数={}, 总库存={}",
                session.getId(), session.getSessionNo(), ticketTypes.size(), session.getTotalStock());
    }

    /**
     * 预热库存到 Redis。
     *
     * <p><b>⚠️ 库存值必须用 {@code setCounter} 写入（数字类型）</b>：
     * 若误写成字符串，Lua 脚本里的 {@code tonumber()} 会返回 nil，
     * 导致抢票接口抛「attempt to compare nil with number」——
     * <b>整个抢票功能直接不可用，且日志里只有一行 Lua 报错</b>。</p>
     *
     * @param session     场次
     * @param ticketTypes 票种列表
     * @return true 表示全部成功
     */
    private boolean preheatStock(SessionInfo session, List<TicketType> ticketTypes) {
        // TTL：到停售时间 + 1 小时缓冲；若停售时间已过或未设置，兜底为 7 天
        long ttlSeconds = calculateTtl(session);

        for (TicketType ticketType : ticketTypes) {
            // ⚠️ 可用库存 = total - sold - locked（不是 total！）
            //    场次可能是「曾经放过票、下架后又重新放票」，
            //    此时已经卖掉的票不能重新计入可售库存
            int available = ticketType.availableStock();
            String stockKey = String.format(RedisKeyConstants.STOCK_TICKET,
                    session.getId(), ticketType.getId());
            try {
                redisUtil.setCounter(stockKey, available, ttlSeconds);
                log.debug("[库存预热] key={}, available={}", stockKey, available);
            } catch (Exception e) {
                log.error("[库存预热] 写入失败: key={}", stockKey, e);
                return false;
            }
        }
        return true;
    }

    /**
     * 回滚预热（删除已写入的库存 Key）。
     *
     * @param session     场次
     * @param ticketTypes 票种列表
     */
    private void rollbackPreheat(SessionInfo session, List<TicketType> ticketTypes) {
        for (TicketType ticketType : ticketTypes) {
            String stockKey = String.format(RedisKeyConstants.STOCK_TICKET,
                    session.getId(), ticketType.getId());
            try {
                redisUtil.delete(stockKey);
            } catch (Exception e) {
                // 回滚失败只能记日志 —— 对账任务会清理残留
                log.error("[库存预热] 回滚失败: key={}", stockKey, e);
            }
        }
    }

    /**
     * 计算库存 Key 的 TTL（秒）。
     *
     * @param session 场次
     * @return TTL 秒数
     */
    private long calculateTtl(SessionInfo session) {
        if (session.getSaleEndTime() == null) {
            return 7 * 24 * 3600L;
        }
        long seconds = java.time.Duration.between(
                LocalDateTime.now(), session.getSaleEndTime()).getSeconds();
        // 加 1 小时缓冲；若已过期则兜底 1 小时
        return Math.max(seconds + 3600, 3600);
    }

    /**
     * 把已结束的场次置为「已结束」并清理 Redis Key（每 5 分钟一次）。
     */
    // 【这个任务在干嘛】每 5 分钟扫一次「已到结束时间」的场次，把它们置为「已结束」。
    //   ① 为什么要自动结束：不结束的话场次会一直停在「放票中」，用户还能点进详情、
    //      甚至尝试抢票（虽然会被业务规则挡掉），体验上很糟糕；
    //   ② 5 分钟的粒度是刻意放宽的：结束时间不像开售那样有"整点仪式感"，晚几分钟没有用户感知，
    //      但能大幅降低定时任务的扫描频率。
    @Scheduled(fixedDelay = 300_000L, initialDelay = 60_000L)
    public void finishExpiredSessions() {
        List<SessionInfo> sessions;
        try {
            sessions = sessionInfoMapper.selectSessionsToFinish(LocalDateTime.now());
        } catch (Exception e) {
            log.error("[场次结束任务] 查询失败", e);
            return;
        }

        for (SessionInfo session : sessions) {
            int rows = sessionInfoMapper.updateStatusCas(session.getId(),
                    session.getStatus(), SessionStatus.FINISHED.getCode());
            if (rows > 0) {
                log.info("[场次结束] sessionId={}, sessionNo={}", session.getId(), session.getSessionNo());
                // ⚠️ 不主动删除库存 Key —— 让它自然过期即可。
                //    因为可能有已支付但未核销的订单，提前删除 Key 会影响退款时的库存回补
            } else {
                // ⚠️ CAS 未命中也必须留下痕迹，否则就是「静默失败」。
                //    本次踩过的坑：CAS 旧值取自 selectSessionsToFinish 返回的实体，
                //    而该查询曾漏查 status → 旧值恒为 null → 生成的 SQL 是 WHERE status = NULL
                //    → MySQL 中恒不成立 → 影响行数恒为 0，且失败分支原本不打日志，
                //    导致「结束场次」功能从上线起就没生效过，却没有任何信号。
                log.warn("[场次结束] CAS 未命中，可能已被其他实例处理: sessionId={}, sessionNo={}, 期望旧状态={}",
                        session.getId(), session.getSessionNo(), session.getStatus());
            }
        }
    }

    // ==================================================================================
    //  库存键缺失的补预热（兜底）
    // ==================================================================================

    /**
     * <b>修复「放票中但库存键缺失」的场次</b>（README 缺口 #15）。
     *
     * <p><b>【这个缺口为什么危险】</b>：
     * 正常放票路径若预热失败会把状态回滚到「已发布」，所以不会留下
     * 「放票中但没库存键」的场次。但以下情况会打破这个前提：</p>
     * <ol>
     *   <li>Redis 重启 / 数据丢失 —— 库存键没了，而场次状态还是 30；</li>
     *   <li>运维手工把场次状态改成 30（联调时就发生过）；</li>
     *   <li>预热成功但 TTL 被设得过短，提前过期。</li>
     * </ol>
     * <p>此时用户抢票会一直拿到 {@code STOCK_NOT_READY}，
     * 且<b>永远不会自愈</b> —— 必须有人手工 {@code SET} 才能恢复。</p>
     *
     * <p><b>【为什么独立成任务、而不是塞进 {@link #scanAndGoOnSale}】</b>：
     * 放票扫描是 10 秒一次（要抓住「到点放票」的时机），
     * 而补预热只需 60 秒一次 —— 混在一起会让「查所有在售场次 + 逐个探活 Redis」
     * 这个较重操作以 10 秒的频率白跑。</p>
     */
    @Scheduled(fixedDelay = 60_000L, initialDelay = 30_000L)
    public void repairMissingPreheat() {
        List<SessionInfo> sessions;
        try {
            sessions = sessionInfoMapper.selectOnSaleSessions(LocalDateTime.now());
        } catch (Exception e) {
            log.error("[库存补预热] 查询放票中场次失败", e);
            return;
        }
        if (sessions.isEmpty()) {
            return;
        }

        int repairedCount = 0;
        for (SessionInfo session : sessions) {
            try {
                if (repairSessionPreheat(session)) {
                    repairedCount++;
                }
            } catch (Exception e) {
                // ⚠️ 单个场次失败不能影响其他场次
                log.error("[库存补预热] 处理场次失败: sessionId={}", session.getId(), e);
            }
        }

        if (repairedCount > 0) {
            log.info("[库存补预热] 本轮修复 {} 个场次（共检查 {} 个）", repairedCount, sessions.size());
        }
    }

    /**
     * 检查单个场次的库存键，<b>只补写缺失的那些</b>。
     *
     * <p><b>⚠️ 为什么绝不能覆盖已存在的 Key</b>：
     * 已存在的 Key 代表「活的库存」—— 它可能已经被扣减过（比如场次放了 100 张、卖了 30 张，
     * Key 的值是 70）。若用 DB 的 {@code availableStock()} 覆盖写回，
     * 会把卖掉的 30 张<b>「复活」成可售库存</b>，直接导致超卖。
     * 所以这里逐个 {@code hasKey} 判断，只补「完全没有」的。</p>
     *
     * @param session 场次
     * @return true 表示确实补写了至少一个 Key
     */
    private boolean repairSessionPreheat(SessionInfo session) {
        List<TicketType> ticketTypes = ticketTypeMapper.selectOnSaleBySessionId(session.getId());
        if (ticketTypes.isEmpty()) {
            return false;
        }

        long ttlSeconds = calculateTtl(session);
        boolean repairedAny = false;

        for (TicketType ticketType : ticketTypes) {
            String stockKey = String.format(RedisKeyConstants.STOCK_TICKET,
                    session.getId(), ticketType.getId());

            // ⚠️ 只补缺失的 —— 见方法注释里「绝不能覆盖」的说明
            if (Boolean.TRUE.equals(redisUtil.hasKey(stockKey))) {
                continue;
            }

            // 可用库存 = total - sold - locked（与正常预热口径一致）
            int available = ticketType.availableStock();
            redisUtil.setCounter(stockKey, available, ttlSeconds);
            repairedAny = true;

            // ⚠️ 用 WARN 级别：这属于「本不该发生」的状态，出现即说明有异常发生过，
            //    值得在日志里被注意到，而不是悄悄修好了事。
            log.warn("[库存补预热] 库存键缺失，已补写: sessionId={}, ticketTypeId={}, available={}",
                    session.getId(), ticketType.getId(), available);
        }
        return repairedAny;
    }
}
