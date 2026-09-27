package com.smartreserve.service.impl;

import com.smartreserve.common.constant.MqConstants;
import com.smartreserve.common.exception.BizException;
import com.smartreserve.common.result.ResultCode;
import com.smartreserve.entity.OutboxMessage;
import com.smartreserve.entity.ReservationOrder;
import com.smartreserve.entity.SessionInfo;
import com.smartreserve.entity.TicketType;
import com.smartreserve.common.enums.OrderStatus;
import com.smartreserve.mapper.OutboxMessageMapper;
import com.smartreserve.mapper.ReservationOrderMapper;
import com.smartreserve.mq.message.OrderIssueMessage;
import com.smartreserve.service.OrderPersistenceService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 订单持久化服务实现
 *
 * <p><b>【在业务链路中的位置和作用】</b>：见接口注释的时序图。
 * 本类是抢票链路中<b>唯一的数据库事务边界</b>。</p>
 *
 * <p><b>【涉及的技术原理】</b></p>
 * <ol>
 *   <li><b>为什么 {@code saveOrderWithIssueMessage} 必须是 {@code public} 且独立成类</b>：
 *       Spring 的 {@code @Transactional} 基于 AOP 动态代理实现。
 *       代理对象在调用时才会开启事务，而<b>类内部的方法调用（{@code this.xxx()}）
 *       不经过代理</b>，因此事务注解会被完全忽略。
 *       <br>这是 Spring 事务失效的<b>头号原因</b>，且不报错、不告警，
 *       只在「写入失败时没有回滚」这种极端场景才暴露，极难排查。</li>
 *
 *   <li><b>快照字段的写入时机</b>：
 *       {@code ticketTypeName}、{@code unitPriceCent} 在下单瞬间从票种表复制过来，
 *       之后<b>永不更新</b>。这是财务系统的铁律 ——
 *       交易凭证上的信息必须在交易发生时固化，运营后续改名/改价不能影响历史订单。</li>
 *
 *   <li><b>冗余字段的归属</b>：{@code sessionStartTime} 也是下单时写入一次，
 *       用于「我的预约」列表按场次时间排序，避免列表查询 join 场次表。
 *       因为场次时间不会变，所以冗余是安全的。</li>
 * </ol>
 *
 * <p><b>【业务边界处理】</b></p>
 * <table border="1">
 *   <tr><th>场景</th><th>处理</th></tr>
 *   <tr><td>订单号碰撞</td>
 *       <td>由 {@code uk_order_no} 唯一索引拦截 → 抛异常 → 事务回滚。
 *           概率约 1/9000（4 位随机数），实际生产应改用「雪花 ID 转 36 进制」
 *           或「Redis INCR 号段」保证全局唯一</td></tr>
 *   <tr><td>requestId 重复</td>
 *       <td>由 {@code uk_request_id} 唯一索引拦截，是幂等的最后一道防线</td></tr>
 *   <tr><td>Outbox 写入失败</td>
 *       <td>与订单写入同一事务 → 一起回滚，不会产生「有订单无消息」的孤儿数据</td></tr>
 *   <tr><td>事务提交前进程崩溃</td>
 *       <td>订单与 Outbox 都没提交 → 数据一致，但 Redis 库存已被预扣 →
 *           由「库存对账任务」扫描 Redis 占位与 DB 订单的差异并回滚</td></tr>
 * </table>
 *
 * <p><b>【并发扩大 10 倍会先出什么问题】</b></p>
 * <ol>
 *   <li><b>唯一索引冲突的频率上升</b>。用户连点、客户端重试在高并发下更常见，
 *       {@code uk_request_id} 冲突会变多。虽然被正确拦截，
 *       但每次冲突都会抛异常 + 回滚事务，成本不低。
 *       <b>应对</b>：把 Redis SETNX 的 TTL 从 30 分钟延长（覆盖整个重试窗口），
 *       让更多重复请求在 Redis 层就被挡住，不落到 DB。</li>
 *   <li><b>雪花 ID 生成器的时钟回拨风险</b>。高并发下若发生 NTP 校时导致时钟回拨，
 *       MyBatis-Plus 的雪花实现会等待或抛异常，<b>直接阻塞整个抢票接口</b>。
 *       <b>应对</b>：监控时钟偏移；改用号段模式（Leaf-segment）避免依赖时钟。</li>
 *   <li><b>事务持有时间变长</b>。事务里包含「INSERT 订单 + INSERT Outbox」两次写入，
 *       并发升高后行锁/间隙锁的等待会增加。
 *       <b>应对</b>：两次插入都是 INSERT 无锁冲突，瓶颈主要在 redo log 刷盘；
 *       可调大 {@code innodb_log_buffer_size}，或把 {@code innodb_flush_log_at_trx_commit}
 *       从 1 调整为 2（牺牲 1 秒数据换取数倍写入性能，资金表慎用）。</li>
 * </ol>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OrderPersistenceServiceImpl implements OrderPersistenceService {

    private final ReservationOrderMapper reservationOrderMapper;
    private final OutboxMessageMapper outboxMessageMapper;
    private final com.fasterxml.jackson.databind.ObjectMapper objectMapper;

    /**
     * 订单号时间部分格式
     */
    /**
     * 订单号时间部分：精确到<b>毫秒</b>。
     *
     * <p>⚠️ 修复记录（2026-09-17 压测发现）：原实现只精确到<b>秒</b>，
     * 配合 4 位随机数（同一秒仅 9000 种组合），在同一秒内产生约 100 笔订单时，
     * 按生日悖论碰撞概率高达 <b>约 43%</b> —— 压测中真实触发：
     * {@code Duplicate entry 'R202609171632504562' for key 'uk_order_no'}，
     * 用户侧表现为 500 系统繁忙。</p>
     */
    private static final DateTimeFormatter ORDER_NO_FORMAT = DateTimeFormatter.ofPattern("yyyyMMddHHmmssSSS");

    /**
     * 同一毫秒内的自增序列（0~999 循环）。
     *
     * <p>单实例内保证「同毫秒不同序列」，因此订单号在单实例下<b>数学上不可能碰撞</b>；
     * 1000/毫秒 的容量远超本项目量级（对应 100 万 QPS）。</p>
     */
    private static final AtomicInteger ORDER_NO_SEQ = new AtomicInteger(0);

    /** 同一毫秒内可用的序列空间（3 位） */
    private static final int ORDER_NO_SEQ_MOD = 1000;

    /**
     * 实例标识（0~99）。
     *
     * <p><b>为什么需要它</b>：单实例内序列自增即可保证唯一，但多实例部署时，
     * 两个 JVM 可能在同一毫秒取到同一个序列号。加一位实例标识把这种概率降到 1/100。</p>
     *
     * <p>⚠️ 生产多实例建议改成<b>显式配置</b>的实例编号（如取自 Pod 名/主机名），
     * 这样可做到绝对唯一；本项目为单实例，随机标识已足够。</p>
     */
    private static final int INSTANCE_TAG = ThreadLocalRandom.current().nextInt(0, 100);

    /**
     * 保存订单与出票消息（同一事务）。
     *
     * @param userId     用户 ID
     * @param session    场次实体
     * @param ticketType 票种实体
     * @param quantity   数量
     * @param requestId  幂等号
     * @param traceId    链路追踪 ID（仅用于日志，实际随消息体传递）
     * @return 落库后的订单实体
     */
    @Override
    // 【这行代码在干嘛】@Transactional 给这个方法划出「事务边界」——抢票链路里唯一的事务范围。
    //   ① 做什么：方法内两次 INSERT（订单表 + Outbox 表）被包在一个事务里。
    //   ② 为什么必须一起提交：如果订单写成功、Outbox 消息没写成功，就会出现「有订单但永远不会出票」的孤儿数据；
    //      有了事务，只要任一步失败就整体回滚，Redis 预扣的库存再由补偿逻辑回补。
    //   ③ 为什么这个注解生效：它必须由「别的类」调用 —— Spring 事务靠 AOP 代理实现，
    //      同一个类内部 this.xxx() 调用绕过代理，@Transactional 会静默失效（这是事务失效的头号原因）。
    @Transactional(rollbackFor = Exception.class)
    public ReservationOrder saveOrderWithIssueMessage(Long userId, SessionInfo session,
                                                      TicketType ticketType, Integer quantity,
                                                      String requestId, String traceId) {
        // ---------- ① 构建订单（含快照字段） ----------
        ReservationOrder order = new ReservationOrder();
        // 【这行代码在干嘛】生成订单号并写进实体。
        //   ① 做什么：调用 generateOrderNo() 拿到一个「毫秒时间戳 + 同毫秒序列 + 实例标识」的字符串，例如 R2026091716325045600142。
        //   ② 为什么不用「秒级时间戳 + 随机数」：那种写法同一秒只有 9000 种组合，同秒 100 单时按生日悖论碰撞概率高达约 43%，
        //      压测里真实撞了 uk_order_no 唯一键、用户看到 500。现在的写法在单实例内数学上不可能碰撞。
        //   ③ 为什么必须有它：order_no 是对外单号，也是 uk_order_no 唯一索引的值 —— 它撞了整笔订单就写不进去。
        order.setOrderNo(generateOrderNo());
        order.setUserId(userId);
        order.setSessionId(session.getId());
        // 冗余快照：列表排序用，避免 join 场次表
        order.setSessionStartTime(session.getStartTime());
        order.setTicketTypeId(ticketType.getId());
        // 快照：票种改名/改价不影响历史订单
        order.setTicketTypeName(ticketType.getName());
        order.setQuantity(quantity);
        // 【这行代码在干嘛】把「下单这一刻」的单价复制进订单（快照字段）。
        //   ① 做什么：从票种表读出 priceCent，写进订单的 unit_price_cent。
        //   ② 为什么是复制而不是「查询时再关联票种」：这是财务凭证的铁律 —— 交易发生时信息必须固化。
        //      运营三个月后把票价从 50 元改成 80 元，历史订单必须仍然是 50 元。
        //   ③ 不这么做会怎样：一旦票种改价，所有历史订单的金额都会跟着变，对账时账对不上，等于账目被篡改。
        order.setUnitPriceCent(ticketType.getPriceCent());
        // 【这行代码在干嘛】算出应付总额：单价 × 数量，单位是「分」。
        //   ① 做什么：50 元 → 5000 分，买 2 张 → 10000 分，直接写进 total_amount_cent。
        //   ② 为什么全项目用 int 分、不用 double 元：double 存不下精确小数，0.1 + 0.2 会得到 0.30000000000000004，
        //      金额一旦有误差，对账和退款全是坑。整数分从头到尾都是精确的。
        //   ③ 为什么在这里算而不是让数据库算：下单瞬间算好并固化，避免「票种改价后重算金额」这种不可能被接受的行为。
        order.setTotalAmountCent(ticketType.getPriceCent() * quantity);
        // 初始状态：0 已受理（等待异步出票）
        // 【这行代码在干嘛】把订单状态设为「已受理」（OrderStatus.CREATED，数值 0）。
        //   ① 做什么：往 t_reservation_order.status 写入 0。
        //   ② 为什么用枚举取码而不是直接写 0：直接写 0 是「魔法数字」；哪天要把「已受理」从 0 改成 5，
        //      就得全项目搜 0 再逐个人工判断语义，必然漏改。用枚举则只改 OrderStatus 一处，所有引用自动跟着变。
        //   ③ 为什么此刻是「已受理」而不是「待支付」：订单刚落库、票还没出。
        //      等异步出票成功，handleOrderIssue() 会把它 CAS 推进到 10 待支付，并开始 15 分钟支付倒计时。
        order.setStatus(OrderStatus.CREATED.getCode());
        order.setRequestId(requestId);
        order.setSource(1);
        // expireTime 在出票完成时计算（见 handleOrderIssue），此处不设置

        // 【这行代码在干嘛】把订单真正写进数据库（整条抢票链路的第一次落盘）。
        //   ① 为什么关心它的副作用：MyBatis-Plus 会把数据库生成的雪花 id 回填到 order 对象，
        //      所以下一段才能用 order.getId() 当作 Outbox 消息的 bizId —— 顺序不能颠倒。
        //   ② 此刻维护了哪些索引：uk_order_no、uk_request_id、idx_user_status_create 等 8 个索引都要更新，
        //      这就是订单表「写多读多」的成本来源（压测时观测到 28 次行锁等待）。
        //   ③ 此刻【还没有】扣数据库库存：sold_stock 是异步出票时才扣的，即「Redis 先预扣、DB 后实扣」。
        reservationOrderMapper.insert(order);

        // ---------- ② 写 Outbox 消息（同一事务） ----------
        // 【下面两步在干嘛】组装「出票消息」并把它写进 Outbox 表（本地消息表）。
        //   ① 做什么：先把订单关键字段序列化成 JSON，再连同一个业务类型/路由键一起落库。
        //   ② 为什么要落库而不是直接发 MQ：直接发可能失败（MQ 挂了/网络抖），消息就丢了；
        //      先和订单同事务写库，再由定时任务可靠投递，落实「不怕丢」。
        //   ③ 为什么和订单在同一个事务里：避免「有订单无消息」——那样的订单永远不会出票，用户付了钱也没票。
        String payload = buildIssueMessagePayload(order, traceId);
        //    一旦订单写成功而消息没写成功，就会出现「有订单但永远不会出票」的孤儿数据。同事务是防这个的
        saveOutboxMessage("ORDER_ISSUE", order.getId(),
                MqConstants.EXCHANGE_ORDER, MqConstants.RK_ORDER_ISSUE,
                payload, traceId);

        log.info("[订单落库] orderNo={}, userId={}, sessionId={}, ticketTypeId={}, quantity={}, amountCent={}",
        //    （含订单号、用户、场次、票种、数量、金额六个关键字段）
                order.getOrderNo(), userId, session.getId(),
                ticketType.getId(), quantity, order.getTotalAmountCent());

        return order;
    }

    /**
     * 写入一条 Outbox 消息。
     *
     * <p>⚠️ 本方法<b>不加</b> {@code @Transactional}：
     * 它需要参与<b>调用方</b>的事务。若加了注解并设为 {@code REQUIRED}（默认），
     * 会加入调用方事务（行为正确）；但若被无事务的方法调用，
     * 它会自己开一个新事务 —— 那就失去了「与业务写入原子」的意义。
     * <b>保持无注解，让事务边界完全由调用方控制</b>，语义最清晰。</p>
     *
     * @param bizType    业务类型
     * @param bizId      业务主键
     * @param exchange   目标交换机
     * @param routingKey 路由键
     * @param payload    消息体 JSON
     * @param traceId    链路追踪 ID
     * @return 写入的 Outbox 记录
     */
    @Override
    // 【这个方法为什么不加 @Transactional】因为它要「参与调用方的事务」，而不是自己开一个。
    //   ① 加了会怎样：若被无事务的方法调用，它会自己新开事务并立即提交，就失去了「与业务写入原子」的意义。
    //   ② 现在的语义：事务边界完全由调用方 saveOrderWithIssueMessage 控制，本方法只负责插入，语义最清晰。
    public OutboxMessage saveOutboxMessage(String bizType, Long bizId, String exchange,
        //    反而失去「与业务写入原子」的意义。保持无注解，让事务边界完全由调用方 saveOrderWithIssueMessage 控制
                                           String routingKey, String payload, String traceId) {
        OutboxMessage outbox = new OutboxMessage();
        outbox.setBizType(bizType);
        outbox.setBizId(bizId);
        outbox.setExchange(exchange);
        outbox.setRoutingKey(routingKey);
        outbox.setPayload(payload);
        outbox.setStatus(0);
        outbox.setRetryCount(0);
        // ⚠️ nextRetryTime 设为当前时间，表示「立即可投递」。
        //    若设为 null，投递线程的 WHERE next_retry_time <= now() 会过滤掉它
        outbox.setNextRetryTime(LocalDateTime.now());
        // 【这行代码在干嘛】把这条待投递消息写进 t_outbox_message（本地消息表）。
        //   ① 为什么叫「本地」：它和业务数据在同一个库、同一个事务里，所以能保证「要么都写、要么都不写」。
        //   ② 之后的流程：OutboxDeliveryTask 每秒扫一次 status=0 且 next_retry_time <= now 的记录去投递，
        //      投递成功后把 status 改为 1，失败则累计 retry_count 并推后重试时间。
        outboxMessageMapper.insert(outbox);

        log.debug("[Outbox写入] bizType={}, bizId={}, routingKey={}, traceId={}",
                bizType, bizId, routingKey, traceId);
        return outbox;
    }

    // ==================================================================================
    //  私有辅助方法
    // ==================================================================================

    /**
     * 生成订单号：{@code R + yyyyMMddHHmmssSSS(毫秒) + 3 位同毫秒序列 + 2 位实例标识}。
     *
     * <p><b>⚠️ 这里踩过一个生产级坑，值得记住</b>：</p>
     * <table border="1">
     *   <tr><th>版本</th><th>构成</th><th>同秒碰撞概率（100 单/秒）</th></tr>
     *   <tr><td>原实现</td><td>秒级时间戳 + 4 位随机（9000 组合）</td>
     *       <td><b>≈43%</b>（生日悖论），压测中确实撞号并返回 500</td></tr>
     *   <tr><td>现实现</td><td>毫秒时间戳 + 同毫秒自增序列 + 实例标识</td>
     *       <td><b>0</b>（单实例内不可能碰撞）</td></tr>
     * </table>
     *
     * <p><b>为什么不是「靠唯一索引兜底」</b>：唯一索引只能保证「不写入重复数据」，
     * 它无法让业务成功 —— 碰撞时抛 {@code DuplicateKeyException}，
     * 用户看到的是 500。真正的兜底必须是<b>不产生碰撞</b>，
     * 唯一索引只应作为最后一道防线，而不是常规路径。</p>
     *
     * @return 订单号，如 {@code R2026091716325045600142}
     */
    private String generateOrderNo() {
        // 【这行代码在干嘛】取当前时间，格式化成 17 位的「年月日时分秒毫秒」字符串，作为订单号前缀。
        //   ① 为什么精确到毫秒：这是撞号修复的核心 —— 秒级精度下同一秒的订单全挤在一个时间片里，
        //      只能靠后面的随机数区分；到毫秒后，同一毫秒内的订单才需要靠序列号区分。
        //   ② 顺带的好处：订单号天然按时间有序，肉眼就能看出下单时间，也便于分库分表按时间路由。
        String timePart = LocalDateTime.now().format(ORDER_NO_FORMAT);
        // 【这行代码在干嘛】取一个「同一毫秒内的自增序列号」（0~999）。
        //   ① getAndIncrement() 是 CAS 原子自增：无锁实现，比 synchronized 轻，并发下也不会拿到重复值。
        //   ② floorMod(...) 取模是为了回绕：序列涨到 1000 就回到 0，保证永远只占 3 位；
        //      用 Math.floorMod 而不是 % ，是为了让负数也能得到正余数（这里虽是正数，但写成 floorMod 更稳）。
        //   ③ 为什么这样就不会撞号：同一毫秒内序列各不相同，不同毫秒时间戳不同 —— 单实例内不可能重复。
        int seq = Math.floorMod(ORDER_NO_SEQ.getAndIncrement(), ORDER_NO_SEQ_MOD);
        // 【这行代码在干嘛】把三段拼成最终订单号：R + 17 位毫秒时间 + 3 位序列 + 2 位实例标识。
        //   ① %03d / %02d 是补零格式化：序列 5 会格式化成 005，保证订单号长度固定（便于索引与肉眼核对）。
        //   ② INSTANCE_TAG 是实例标识：单实例其实用不上，但多实例部署时两个 JVM 可能在同一毫秒取到同一序列号，
        //      加上它就把碰撞概率再降到 1/100。（生产环境应换成显式配置的实例编号，做到绝对唯一。）
        return String.format("R%s%03d%02d", timePart, seq, INSTANCE_TAG);
    }

    /**
     * 构建出票消息的 JSON 载荷。
     *
     * <p><b>为什么只带 ID 与不可变字段</b>：
     * 消息在队列中可能积压数秒到数分钟，期间订单状态可能已变化。
     * 只带「下单瞬间确定、后续不变」的字段（quantity、ticketTypeId），
     * 让消费者<b>实时查询</b>订单状态，避免「消息里的数据已过期」。</p>
     *
     * <p><b>⚠️ 为什么必须用 ObjectMapper 而不是手工拼 JSON（踩过的坑）</b>：
     * <pre>
     *   ❌ 手工 String.format 拼接：
     *      String.format("{\"sendTime\":\"%s\"}", LocalDateTime.now())
     *      → 输出 "2026-09-16T19:54:00.882929"（ISO 格式，LocalDateTime.toString() 的默认行为）
     *
     *   ❌ 反序列化时用的是 Spring 配置的 ObjectMapper：
     *      它按 application.yml 的 spring.jackson.date-format 解析，
     *      期望 "yyyy-MM-dd HH:mm:ss" 格式
     *      → 抛异常：Cannot deserialize value of type java.time.LocalDateTime
     *                from String "2026-09-16T19:54:00.882929"
     *
     *   ✅ 序列化与反序列化必须用【同一个 ObjectMapper】：
     *      这样格式完全对称，不会出现「能序列化不能反序列化」的问题。
     *      手工拼接 JSON 还有两个隐患：
     *        ① 字符串里的引号、换行没有转义 → JSON 结构被破坏
     *        ② 新增字段时容易漏改 → 反序列化失败
     * </pre>
     * <p><b>教训</b>：凡是「序列化 / 反序列化」成对出现的场景，
     * 必须使用同一个配置的对象，绝不要手工拼装。</p>
     *
     * @param order   订单实体
     * @param traceId 链路追踪 ID
     * @return JSON 字符串
     */
    private String buildIssueMessagePayload(ReservationOrder order, String traceId) {
        OrderIssueMessage message = OrderIssueMessage.of(
        //    状态类字段（如 status）故意不带，让消费者实时查库，避免「消息里的数据已过期」
                order.getId(),
                order.getOrderNo(),
                order.getUserId(),
                order.getSessionId(),
                order.getTicketTypeId(),
                order.getQuantity(),
                traceId);
        return toJson(message);
    }

    /**
     * 对象转 JSON。
     *
     * <p>⚠️ 序列化失败时抛异常而非返回空对象 ——
     * 空对象会导致消息投递后被消费者解析出 null 字段，
     * 报出完全看不出根因的错误。宁可在这里失败得明明白白。</p>
     *
     * @param obj 对象
     * @return JSON 字符串
     */
    private String toJson(Object obj) {
        try {
        // 【这行代码在干嘛】把对象序列化成 JSON 字符串。
        //   ① 为什么必须用「同一个 ObjectMapper」：消费端也用 Spring 配置的那个来反序列化，
        //      日期格式等规则完全对称。手工拼 JSON 曾导致「能序列化、但反序列化报错」——
        //      因为 LocalDateTime 默认输出 ISO 格式（2026-09-16T19:54:00.882929），而反序列化端期望 yyyy-MM-dd HH:mm:ss。
        //   ② 为什么失败要抛异常：返回空对象会让消费者收到一堆 null 字段，报出完全看不出根因的错误。
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            throw new BizException(ResultCode.INTERNAL_SERVER_ERROR,
        //    报出完全看不出根因的错误。宁可在这里失败得明明白白（异常链里带上原始 cause）
                    "消息序列化失败: " + e.getMessage(), e);
        }
    }
}
