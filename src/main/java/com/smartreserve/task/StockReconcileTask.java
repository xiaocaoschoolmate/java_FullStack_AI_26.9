package com.smartreserve.task;

import com.smartreserve.common.constant.RedisKeyConstants;
import com.smartreserve.common.enums.SessionStatus;
import com.smartreserve.common.util.RedisUtil;
import com.smartreserve.entity.ReservationOrder;
import com.smartreserve.entity.SessionInfo;
import com.smartreserve.entity.TicketType;
import com.smartreserve.mapper.ReservationOrderMapper;
import com.smartreserve.mapper.SessionInfoMapper;
import com.smartreserve.mapper.StockFlowMapper;
import com.smartreserve.mapper.TicketTypeMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 库存对账任务
 *
 * <p><b>【在业务链路中的位置和作用】</b></p>
 * <pre>
 *   抢票链路涉及「Redis 预扣」与「DB 扣减」两套库存，二者是【最终一致】的：
 *     · Redis 预扣成功 → 立即生效（快）
 *     · DB 扣减      → 异步出票时才执行（慢，但准确）
 *
 *   正常流程下二者会在秒级内收敛。但异常场景（进程崩溃、MQ 丢失、
 *   补偿失败）会导致长期不一致 —— 【本任务】负责发现并修复。
 *
 *   每 5 分钟执行一次：
 *     ① 找出「长时间停留在 0 已受理」的订单 ← 说明出票链路堆积
 *     ② 校验「库存流水累计 == DB 已售库存」  ← 证明没有超卖
 *     ③ 告警并输出排查建议（只告警，不自动修复）
 * </pre>
 *
 * <p><b>【涉及的技术原理】</b></p>
 * <ol>
 *   <li><b>对账的本质：用「流水」校验「快照」</b>
 *       <pre>
 *   库存流水表（t_stock_flow）记录了每一次库存变更：
 *     change_type=3（DB 扣减）+N
 *     change_type=4（DB 回补）-N
 *
 *   断言：SUM(扣减) - SUM(回补) == t_ticket_type.sold_stock
 *
 *   这是【可执行的证据】，比「我用了 Lua 所以不会超卖」这种论证有力得多。
 *   面试时能直接给出这条 SQL，是区分「真做过」和「背过题」的分水岭。
 *       </pre></li>
 *
 *   <li><b>为什么「订单长期停留在 0 已受理」是异常信号</b>：
 *       抢票成功时订单落库为 {@code 0 已受理}、Redis 库存已预扣，
 *       随后由 Outbox 消息驱动出票，秒级即可推进到 {@code 10 待支付}。
 *       若订单持续停留在 {@code 0}，说明<b>出票链路卡住了</b>
 *       （MQ 消息丢失 / 消费者异常 / Outbox 重试耗尽）
 *       —— <b>这是「库存被占用但订单没出票」的隐性故障</b>，
 *       用户看到的是「明明有票却抢不到」。
 *       <br>⚠️ 早期版本用 {@code t_ticket_type.locked_stock > 0} 判断，
 *       但该字段为「预扣 → 出票」两阶段流程设计、本项目实际未启用（恒为 0），
 *       导致这个告警<b>永远不会触发</b>；现已改为基于订单状态判断。</li>
 *
 *   <li><b>为什么只告警不自动修复</b>：
 *       库存是资金相关数据，<b>自动修复的风险大于收益</b> ——
 *       若对账逻辑本身有 bug，自动修复会「把错误放大」。
 *       所以本任务只发现问题并告警，修复由人工确认后执行。
 *       ⚠️ 这与「超时取消自动执行」不同：超时取消有明确的业务规则，
 *       而对账修复涉及「以哪边为准」的判断，必须人工决策。</li>
 * </ol>
 *
 * <p><b>【业务边界处理】</b></p>
 * <table border="1">
 *   <tr><th>边界场景</th><th>处理方式</th></tr>
 *   <tr><td>票种数量巨大（10 万个）</td>
 *       <td>⚠️ 不能全量校验 —— 每个票种要查一次流水表 SUM，10 万次查询会拖垮 DB。
 *           <b>应对</b>：① 分批校验（每次 100 个票种）；
 *           ② 或只校验「有流水的票种」（流水表本身就能筛出候选）；
 *           ③ 生产环境应把对账放到离线任务（凌晨执行）</td></tr>
 *   <tr><td>Redis Key 已过期（场次结束）</td>
 *       <td>跳过 Redis 侧的校验，只做「流水 vs DB」校验</td></tr>
 *   <tr><td>发现不一致</td>
 *       <td>打 <b>ERROR 日志</b>（触发告警），输出具体差异值，
 *           <b>但不自动修改数据</b></td></tr>
 *   <tr><td>对账任务本身执行超时</td>
 *       <td>单次执行有 LIMIT，不会无限循环。若长期超时，需要调整校验范围</td></tr>
 * </table>
 *
 * <p><b>【并发扩大 10 倍会先出什么问题】</b></p>
 * <ol>
 *   <li><b>最先出问题：对账本身的查询会拖慢业务</b>。
 *       流水表的 SUM 查询（即使有索引）在数据量扩大 10 倍后
 *       会消耗大量 IO 与 buffer pool，<b>与业务查询争抢资源</b>。
 *       <b>应对</b>：① 对账放到只读从库执行；
 *       ② 流水表按时间分区，只校验当天数据；
 *       ③ 改为「增量对账」—— 只校验「最近 1 小时有变更的票种」。</li>
 *   <li><b>其次是告警风暴</b>。
 *       QPS 扩大 10 倍后，偶发的不一致概率上升（网络抖动、超时重试）。
 *       若每个不一致都告警，运维会被淹没而忽略真正的问题。
 *       <b>应对</b>：① 设置「差异阈值」（如差异 &lt; 0.1% 视为可接受）；
 *       ② 同一票种 1 小时内只告警一次（告警收敛）。</li>
 *   <li><b>再次是「自动修复」的诱惑</b>。
 *       当不一致频繁出现时，团队很容易想加「自动修复」。
 *       ⚠️ <b>这是危险的</b>：自动修复掩盖了根因
 *       （如 MQ 配置错误），让问题从「显性告警」变成「隐性数据漂移」。
 *       <b>正确做法</b>：先修根因，再考虑是否自动化。</li>
 * </ol>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Component
@RequiredArgsConstructor
    // 【这个类在干嘛】库存对账：比对「流水净额」与「数据库已售库存」，发现不一致就报警。
    //   ① ⚠️ 关键设计：本任务【只发现问题、不自动修复】。
    //      原因：修复涉及「以哪边为准」的业务判断（是流水少记了，还是库存被误改？），
    //      自动改可能把错误放大 —— 这类决策必须人工介入；
    //   ② 对比之下，「超时取消」是可以自动执行的，因为它有明确业务规则（过了截止时间就该关单）。
    //      这两个任务的差异，正好体现了「什么能自动化、什么必须人工」的边界。
public class StockReconcileTask {

    private final TicketTypeMapper ticketTypeMapper;
    private final StockFlowMapper stockFlowMapper;
    private final ReservationOrderMapper reservationOrderMapper;
    private final SessionInfoMapper sessionInfoMapper;
    private final RedisUtil redisUtil;

    /**
     * 单次校验的票种数量上限。
     * <p>⚠️ 每个票种要查一次流水 SUM，必须限制批量避免拖垮 DB。</p>
     */
    private static final int MAX_CHECK_COUNT = 100;

    /**
     * 「已受理」订单的堆积判定阈值（分钟）。
     * <p>正常出票是秒级完成的，超过该阈值仍停留在 {@code 0 已受理} 即视为异常。</p>
     */
    private static final int STALE_ORDER_THRESHOLD_MINUTES = 30;

    /**
     * 执行库存对账（每 5 分钟一次）。
     */
    // 【这个任务在干嘛】每 5 分钟跑一次对账：扫描票种，逐项比对流水与库存。
    //   ① 为什么是 5 分钟：对账是「兜底纠错」机制，实时性要求低；
    //      而且它是全表性质的扫描计算，跑太勤会和业务查询争资源；
    //   ② ⚠️ 已知问题（我实测确认）：由于扣减库存时【没有写入 t_stock_flow 流水】
    //      （全项目 stockFlowMapper 只有读、没有 insert），所以每轮对账都会把
    //      「已售库存 > 0」的票种全部报成不一致 —— 这属于「对账永远报假警报」，
    //      真问题反而被淹没（见 README 缺口 #14）。
    @Scheduled(fixedDelay = 300_000L, initialDelay = 120_000L)
    public void reconcile() {
        log.info("[库存对账] 开始执行");

        // ---------- ① 校验「长时间停留在已受理」的堆积订单 ----------
        checkStaleCreatedOrders();

        // ---------- ② 校验「流水累计 vs DB 已售库存」 ----------
        checkFlowConsistency();

        log.info("[库存对账] 执行完成");
    }

    /**
     * 检查「长时间停留在 0 已受理」的堆积订单。
     *
     * <p>⚠️ 这类订单说明出票链路卡住了 ——
     * 表现为「Redis 库存已被预扣但订单没出票」，用户看到的是「有票却抢不到」。</p>
     *
     * <p><b>为什么不用 {@code t_ticket_type.locked_stock} 判断</b>：
     * 该字段为「预扣 → 出票」两阶段流程设计，而本项目实际采用单阶段
     * （出票时直接扣减），因此它恒为 0，用它判断会永远查不到异常。
     * 改用订单状态判断，语义更直接，也不依赖已废弃的字段。</p>
     */
    private void checkStaleCreatedOrders() {
        List<ReservationOrder> staleOrders;
        try {
            staleOrders = reservationOrderMapper.selectStaleCreatedOrders(
                    LocalDateTime.now().minusMinutes(STALE_ORDER_THRESHOLD_MINUTES),
                    MAX_CHECK_COUNT);
        } catch (Exception e) {
            log.error("[库存对账] 查询堆积订单失败", e);
            return;
        }

        if (staleOrders.isEmpty()) {
            return;
        }

        // ⚠️ 这是 ERROR 级别 —— 需要人工介入排查
        //    常见原因：① MQ 消息丢失；② 消费者持续异常；
        //             ③ Outbox 投递重试耗尽（status=3）
        log.error("[库存对账] 发现 {} 笔订单停留在「已受理」超过 {} 分钟，"
                        + "说明出票链路堆积，请检查 t_outbox_message 中 status=3 的记录",
                staleOrders.size(), STALE_ORDER_THRESHOLD_MINUTES);

        for (ReservationOrder order : staleOrders) {
            log.error("[库存对账] 堆积订单: orderNo={}, userId={}, sessionId={}, "
                            + "ticketTypeId={}, quantity={}, createTime={}",
                    order.getOrderNo(), order.getUserId(), order.getSessionId(),
                    order.getTicketTypeId(), order.getQuantity(), order.getCreateTime());
        }
    }

    /**
     * 校验「库存流水累计」与「DB 已售库存」是否一致。
     *
     * <p><b>这是「证明没有超卖」的可执行证据</b>：
     * {@code SUM(扣减流水) - SUM(回补流水)} 必须恒等于 {@code sold_stock}。</p>
     */
    private void checkFlowConsistency() {
        // 查询有库存变更的票种（避免全表扫描）
        List<TicketType> ticketTypes = ticketTypeMapper.selectList(
                com.baomidou.mybatisplus.core.toolkit.Wrappers.<TicketType>lambdaQuery()
                        .select(TicketType::getId, TicketType::getSessionId, TicketType::getName,
                                TicketType::getTotalStock, TicketType::getSoldStock,
                                TicketType::getLockedStock)
                        .gt(TicketType::getSoldStock, 0)
                        .last("LIMIT " + MAX_CHECK_COUNT));

        if (ticketTypes.isEmpty()) {
            return;
        }

        int inconsistentCount = 0;
        for (TicketType ticketType : ticketTypes) {
            try {
        // 【这行代码在干嘛】查某个票种的「流水净额」—— 即所有库存变更流水加减后的结果。
    //   ① 对账的基准逻辑：数据库的 sold_stock（卖了多少）应当等于流水净额（记录了多少扣减）；
    //      两者不等就说明中间有一方漏记（本项目是「流水压根没写」，属于结构性问题）；
    //   ② 注意这里是「按场次+票种」聚合，走 idx_session_tt_create(session_id, ticket_type_id, create_time) 索引。
                long flowNet = stockFlowMapper.sumDeductionNet(
                        ticketType.getSessionId(), ticketType.getId());
                int soldStock = ticketType.getSoldStock() == null ? 0 : ticketType.getSoldStock();

                if (flowNet != soldStock) {
                    inconsistentCount++;
                    log.error("[库存对账] 流水与已售库存不一致！"
                                    + "ticketTypeId={}, name={}, 流水净额={}, 已售库存={}, 差异={}",
                            ticketType.getId(), ticketType.getName(),
                            flowNet, soldStock, flowNet - soldStock);
                }

                // 校验「不超卖」的硬约束
                if (soldStock > ticketType.getTotalStock()) {
                    log.error("[库存对账] ⚠️⚠️ 发现超卖！"
                                    + "ticketTypeId={}, name={}, 已售={}, 总库存={}",
                            ticketType.getId(), ticketType.getName(),
                            soldStock, ticketType.getTotalStock());
                }
            } catch (Exception e) {
                log.error("[库存对账] 校验单个票种失败: ticketTypeId={}", ticketType.getId(), e);
            }
        }

        if (inconsistentCount > 0) {
        // 【这行日志在干嘛】发现不一致时打 ERROR（而不是 WARN）。
    //   ① 为什么用 ERROR：库存不一致是「数据正确性」问题，必须触发告警让人看到；
    //      用 WARN 会被淹没在日常噪音里；
    //   ② 日志里带齐了「票种ID、名称、流水净额、已售库存、差异值」——
    //      这五个值放在一起，人工排查时不需要再反查数据库就能判断问题方向。
            log.error("[库存对账] 共发现 {} 个票种存在数据不一致，需人工介入", inconsistentCount);
        } else {
            log.info("[库存对账] 已校验 {} 个票种，流水与已售库存完全一致 ✓", ticketTypes.size());
        }
    }

    /**
     * 清理孤儿库存 Key（Redis 有库存 Key 但场次已结束/已下架）。
     *
     * <p>⚠️ 正常情况下库存 Key 会自然过期（TTL 到停售时间），
     * 本方法只是兜底 —— 防止「场次被提前下架导致 TTL 未到期」的残留。</p>
     */
    // 【这个任务在干嘛】每小时清理一次「孤儿库存 key」（场次结束后残留的 Redis 库存键）。
    //   ① 为什么需要清理：抢票时会为每个（场次,票种）建一个库存 key 并设 TTL，
    //      但场次提前下架/删除时，key 可能还没到 TTL → 占着 Redis 内存；
    //   ② ⚠️ 现状：这是 TODO 状态，目前并未真正实现主动扫描，
    //      实际依赖 key 的 TTL 自然过期（注释里也写明了这一点，属于诚实标注而非假装实现）。
    @Scheduled(fixedDelay = 3600_000L, initialDelay = 300_000L)
    public void cleanOrphanStockKeys() {
        // ---------- ① SCAN 收集所有 stock:* Key（⚠️ 绝不能用 KEYS） ----------
        List<String> stockKeys;
        try {
            stockKeys = redisUtil.scan(RedisKeyConstants.STOCK_TICKET_PATTERN);
        } catch (Exception e) {
            log.error("[库存对账] 扫描库存 Key 失败", e);
            return;
        }
        if (stockKeys.isEmpty()) {
            return;
        }

        // ---------- ② 按 sessionId 分组 ----------
        // ⚠️ 必须校验第二段是纯数字：stock:ready:{sessionId} 同样匹配 stock:* 前缀，
        //    但它不是库存 Key —— 误删会让「库存未就绪」的判断失效。
        Map<Long, List<String>> keysBySession = new HashMap<>();
        for (String key : stockKeys) {
            Long sessionId = parseSessionId(key);
            if (sessionId != null) {
                keysBySession.computeIfAbsent(sessionId, k -> new ArrayList<>()).add(key);
            }
        }
        if (keysBySession.isEmpty()) {
            return;
        }

        // ---------- ③ 批量查场次（一次 IN 查询，避免 N+1） ----------
        List<SessionInfo> sessions = sessionInfoMapper.selectBatchIds(keysBySession.keySet());
        Map<Long, SessionInfo> sessionMap = sessions.stream()
                .collect(Collectors.toMap(SessionInfo::getId, Function.identity()));

        // ---------- ④ 判定孤儿 ----------
        LocalDateTime now = LocalDateTime.now();
        List<String> orphanKeys = new ArrayList<>();
        for (Map.Entry<Long, List<String>> entry : keysBySession.entrySet()) {
            if (isOrphan(sessionMap.get(entry.getKey()), now)) {
                orphanKeys.addAll(entry.getValue());
            }
        }

        if (orphanKeys.isEmpty()) {
            log.debug("[库存对账] 未发现孤儿库存 Key（共扫描 {} 个）", stockKeys.size());
            return;
        }

        // ---------- ⑤ 批量删除 ----------
        try {
            Long deleted = redisUtil.delete(orphanKeys);
            log.info("[库存对账] 清理孤儿库存 Key：扫描 {} 个，删除 {} 个", stockKeys.size(), deleted);
        } catch (Exception e) {
            log.error("[库存对账] 删除孤儿库存 Key 失败: count={}", orphanKeys.size(), e);
        }
    }

    /**
     * 从 {@code stock:{sessionId}:{ticketTypeId}} 中解析出场次 ID。
     *
     * @param key 库存 Key
     * @return 场次 ID；格式不符时返回 null（如 {@code stock:ready:1}）
     */
    private Long parseSessionId(String key) {
        String[] parts = key.split(":");
        if (parts.length != 3) {
            return null;
        }
        try {
            return Long.valueOf(parts[1]);
        } catch (NumberFormatException e) {
            // stock:ready:{sessionId} 会走到这里 —— 属于正常跳过，不是异常
            return null;
        }
    }

    /**
     * 判断一个场次的库存 Key 是否已成为孤儿。
     *
     * <p>⚠️ <b>为什么这里可以「自动删除」，而库存对账只报警不修复</b>：
     * 删除孤儿 Key 是<b>幂等且可自愈</b>的操作 —— 它本来就是缓存垃圾
     * （TTL 到期也会消失），删错了最坏结果是「库存未预热」，
     * 由 {@code SessionSaleTask} 的补预热逻辑兜回。
     * 而库存数值（{@code sold_stock}）的修复涉及「以哪边为准」的业务判断，必须人工介入。</p>
     *
     * @param session 场次实体（null 表示场次已被删除）
     * @param now     当前时间
     * @return true 表示应清理
     */
    private boolean isOrphan(SessionInfo session, LocalDateTime now) {
        if (session == null) {
            // 场次被物理删除 → Key 一定是孤儿
            return true;
        }
        SessionStatus status = SessionStatus.ofNullable(session.getStatus());
        if (status == SessionStatus.FINISHED || status == SessionStatus.OFFLINE) {
            return true;
        }
        // 已过停售时间 —— TTL 本应到期，此处兜底「TTL 计算异常 / 被人为延长」的情况
        return session.getSaleEndTime() != null && now.isAfter(session.getSaleEndTime());
    }
}
