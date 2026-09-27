package com.smartreserve.service;

import com.smartreserve.entity.OutboxMessage;
import com.smartreserve.entity.ReservationOrder;
import com.smartreserve.entity.SessionInfo;
import com.smartreserve.entity.TicketType;

/**
 * 订单持久化服务
 *
 * <p><b>【在业务链路中的位置和作用】</b></p>
 * <pre>
 *   抢票接口（ReservationOrderServiceImpl.submitReservation）
 *     ├─ ① 幂等校验        Redis
 *     ├─ ② 限购占用        Redis Lua
 *     ├─ ③ 库存预扣        Redis Lua      ← 到这一步为止，全在 Redis，不碰 DB
 *     └─ ④ 【本服务】订单落库 + Outbox 消息写入  ← 唯一的 DB 事务边界
 *
 *   MQ 消费者（handleOrderIssue）
 *     ├─ ① 状态 CAS
 *     ├─ ② DB 库存确认
 *     ├─ ③ 【本服务】生成票券（批量插入）        ← 另一个 DB 事务边界
 *     └─ ④ 【本服务】写延时消息到 Outbox
 * </pre>
 * <p><b>为什么要单独抽一个 Service</b>：见下方「技术原理」第 2 点。</p>
 *
 * <p><b>【涉及的技术原理】</b></p>
 * <ol>
 *   <li><b>本地消息表（Outbox 模式）</b>：
 *       「订单写入」与「消息写入」必须在<b>同一个本地事务</b>中，
 *       要么都成功、要么都失败。这样就不会出现
 *       「订单存在但消息没发出去 → 订单永远卡在初始状态」的问题。
 *       之后再由独立线程轮询 Outbox 表把消息投递到 MQ，
 *       投递失败则重试 —— 用「本地事务 + 至少一次投递 + 消费者幂等」
 *       替代「分布式事务」，避免引入 Seata 的重量级开销。</li>
 *
 *   <li><b>⚠️ 为什么必须独立成类（Spring AOP 的经典陷阱）</b>：
 *       <pre>
 *   ❌ 错误做法：在 ReservationOrderServiceImpl 内部定义并调用
 *      public String submitReservation(...) {
 *          ...
 *          saveOrderAndOutbox(...);          // ← 同类内部调用，this.xxx()
 *      }
 *      @Transactional
 *      protected ReservationOrder saveOrderAndOutbox(...) { ... }
 *      → @Transactional 【完全不生效】！
 *        因为 Spring 事务依赖 AOP 代理，同类内部调用不经过代理对象。
 *        后果：订单写入成功但 Outbox 写入失败时不会回滚，
 *              消息永远发不出去，订单永久卡在 0 CREATED 状态。
 *
 *   ✅ 正确做法：抽到独立的 Service 类
 *      reservationService → orderPersistenceService.saveOrderAndOutbox(...)
 *      → 跨类调用，走代理，事务生效
 *       </pre>
 *       <b>判断标准</b>：只要一个方法上有 {@code @Transactional} / {@code @Async}，
 *       且它可能被<b>同一个类</b>的其他方法调用，就必须抽出去。</li>
 *
 *   <li><b>为什么 {@code submitReservation} 整体不加 {@code @Transactional}</b>：
 *       Redis 操作<b>不参与</b>数据库事务。若把整个抢票方法包在事务里，
 *       会给人「Redis 扣减也会跟着回滚」的错觉 ——
 *       而实际上 Redis 已经扣掉了，事务回滚并不会还回去。
 *       <b>明确事务边界（只包住 DB 写入），Redis 侧用补偿任务兜底</b>，
 *       比虚假的「全局强一致」更安全、也更容易排查。</li>
 * </ol>
 *
 * <p><b>【业务边界处理】</b></p>
 * <table border="1">
 *   <tr><th>边界场景</th><th>处理方式</th></tr>
 *   <tr><td><b>库存扣到一半失败</b>（Redis 预扣成功，DB 落库失败）</td>
 *       <td>本服务抛出异常 → 外层捕获后<b>回滚 Redis 库存 + 释放限购额度</b>；
 *           若外层也失败（如进程被 kill），由「库存对账定时任务」
 *           扫描「Redis 有占位但 DB 无对应订单」的记录并补偿</td></tr>
 *   <tr><td><b>重复预约</b>（同一 requestId 并发提交）</td>
 *       <td>① Redis SETNX 挡掉绝大部分；
 *           ② 落到 DB 时由 {@code uk_request_id} 唯一索引拦截，
 *           抛 {@code DuplicateKeyException} → 全局异常处理器返回「请勿重复提交」</td></tr>
 *   <tr><td><b>订单号生成冲突</b></td>
 *       <td>订单号 = {@code R + yyyyMMddHHmmss + 4位随机}，
 *           理论上存在极小概率碰撞，由 {@code uk_order_no} 唯一索引兜底</td></tr>
 *   <tr><td><b>Outbox 写入失败</b></td>
 *       <td>与订单写入在同一个事务 → 一起回滚，不会产生「孤儿订单」</td></tr>
 * </table>
 *
 * <p><b>【并发扩大 10 倍会先出什么问题】</b></p>
 * <ol>
 *   <li><b>先出问题的是 {@code t_outbox_message} 表的轮询查询</b>。
 *       投递线程每秒扫一次 {@code status=0 AND next_retry_time <= now()}，
 *       QPS 扩大 10 倍后待投递消息激增，这个查询会变成热点。
 *       <b>应对</b>：① 投递成功后立即把 status 置 1（本服务已做）；
 *       ② 定期归档已投递消息；③ 改用「事务提交后立即投递 + 轮询兜底」双通道。</li>
 *   <li><b>其次是订单表的写入吞吐</b>。订单表有 6 个索引，
 *       每次 INSERT 要维护 6 棵 B+ 树。QPS 上万后写入会成为瓶颈。
 *       <b>应对</b>：① 按 {@code user_id} 分表（表设计时已固定分片键）；
 *       ② 减少非必要索引；③ 订单表只保留必要字段，明细拆到子表。</li>
 *   <li><b>再次是自增式的主键热点</b>。本项目用雪花 ID（趋势递增但非连续），
 *       比自增 ID 的写入热点要好，但仍有「同一秒内 ID 集中」的问题。
 *       <b>应对</b>：雪花 ID 的 workerId 打散，或改用号段模式。</li>
 * </ol>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
public interface OrderPersistenceService {

    /**
     * 在<b>同一个事务</b>中保存订单与出票消息（Outbox）。
     *
     * @param userId       用户 ID
     * @param session      场次实体
     * @param ticketType   票种实体
     * @param quantity     数量
     * @param requestId    幂等号
     * @param traceId      链路追踪 ID
     * @return 落库后的订单实体（含生成的雪花 ID）
     */
    ReservationOrder saveOrderWithIssueMessage(Long userId, SessionInfo session,
                                               TicketType ticketType, Integer quantity,
                                               String requestId, String traceId);

    /**
     * 写入一条 Outbox 消息（参与调用方的事务）。
     *
     * @param bizType    业务类型
     * @param bizId      业务主键
     * @param exchange   目标交换机
     * @param routingKey 路由键
     * @param payload    消息体 JSON
     * @param traceId    链路追踪 ID
     * @return 写入的 Outbox 记录
     */
    OutboxMessage saveOutboxMessage(String bizType, Long bizId, String exchange,
                                    String routingKey, String payload, String traceId);
}
