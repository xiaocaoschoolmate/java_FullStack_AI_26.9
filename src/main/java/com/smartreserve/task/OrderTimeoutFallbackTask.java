package com.smartreserve.task;

import com.smartreserve.entity.ReservationOrder;
import com.smartreserve.mapper.ReservationOrderMapper;
import com.smartreserve.mq.message.OrderTimeoutMessage;
import com.smartreserve.service.ReservationOrderService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 订单超时兜底任务
 *
 * <p><b>【在业务链路中的位置和作用】</b></p>
 * <pre>
 *   正常路径：出票完成 → 发延时消息 → 15 分钟后 MQ 投递 → handleOrderTimeout()
 *
 *   【本任务】兜底路径：每 1 分钟扫一次 DB
 *     找出 status=10 且 expire_time &lt; now 的订单 → 直接调用 handleOrderTimeout()
 *
 *   两条路径最终都走【订单状态 CAS】→ 只有一个能成功 → 副作用只执行一次
 * </pre>
 *
 * <p><b>【涉及的技术原理】</b></p>
 * <ol>
 *   <li><b>为什么必须有兜底（延时消息会丢）</b>：
 *       <table border="1">
 *         <tr><th>丢失原因</th><th>说明</th></tr>
 *         <tr><td>Broker 重启</td><td>未持久化的消息丢失</td></tr>
 *         <tr><td>队列被误删</td><td>运维误操作</td></tr>
 *         <tr><td>死信转发异常</td><td>TTL 到期后转发到 DLX 的过程失败</td></tr>
 *         <tr><td>消费者宕机且消息已 ACK</td><td>手动 ACK 模式下概率低，但仍有可能</td></tr>
 *       </table>
 *       <b>一旦消息丢失，订单会永久卡在「待支付」，库存被永久占用</b> ——
 *       场次总共就那么多票，这是不可接受的。所以必须有 DB 扫描兜底。</li>
 *
 *   <li><b>为什么双触发不会重复处理</b>：
 *       两条路径最终都执行
 *       {@code UPDATE t_reservation_order SET status=60 WHERE id=? AND status=10}。
 *       <b>CAS 天然幂等</b> —— 只有一个能成功，另一个影响行数为 0 直接返回。
 *       这就是「CAS 相比「先查再改」的核心优势」。</li>
 *
 *   <li><b>为什么用 {@code ORDER BY expire_time} + {@code LIMIT}</b>：
 *       保证「先超时的先处理」（公平性），同时避免积压时一次查出海量数据。</li>
 * </ol>
 *
 * <p><b>【业务边界处理】</b></p>
 * <table border="1">
 *   <tr><th>边界场景</th><th>处理方式</th></tr>
 *   <tr><td>订单已被用户取消</td>
 *       <td>CAS 影响行数为 0 → 直接跳过，<b>不重复回补库存</b></td></tr>
 *   <tr><td>订单已支付（但 expire_time 已过）</td>
 *       <td>CAS 影响行数为 0（status 已是 30）→ 跳过。
 *           ⚠️ 这依赖「支付成功后立即更新 status」，
 *           若支付回调延迟导致 status 还是 10，会产生<b>误关闭已支付订单</b>。
 *           <b>应对</b>：扫描条件里排除「有成功支付流水」的订单
 *           （本项目简化为依赖支付回调的及时性，生产环境必须加这层校验）</td></tr>
 *   <tr><td>单批订单全部处理失败</td>
 *       <td>不影响下一轮扫描（每批独立）。若连续多轮失败，日志会持续报错 → 触发告警</td></tr>
 *   <tr><td>积压大量超时订单</td>
 *       <td>LIMIT 200 分批处理，靠「每分钟执行」逐步消化。
 *           若积压严重（如 10 万单），需要 500 分钟才能处理完 ——
 *           <b>此时应临时调高频率或手动触发批量处理</b></td></tr>
 *   <tr><td>处理单个订单时抛异常</td>
 *       <td>try-catch 包住单个订单的处理，<b>不让一个失败影响整批</b></td></tr>
 * </table>
 *
 * <p><b>【并发扩大 10 倍会先出什么问题】</b></p>
 * <ol>
 *   <li><b>最先出问题：{@code idx_status_expire} 的范围扫描</b>。
 *       每分钟扫一次 {@code status=10 AND expire_time < now()}。
 *       待支付订单量扩大 10 倍后（如 10 万单），
 *       这个范围扫描每次要读 10 万行 —— 即使走索引，
 *       也会占用大量 buffer pool 并产生明显的 IO。
 *       <b>应对</b>：① 改用 Redis ZSet 存「待超时订单」
 *       （score = expire_time），用 {@code ZRANGEBYSCORE 0 now} 精确取到期订单，
 *       <b>完全避开 DB 扫描</b>；② 或按 expire_time 分区，
 *       只扫「当前时间所在的分区」。</li>
 *   <li><b>其次是「误关闭已支付订单」的风险上升</b>。
 *       QPS 扩大 10 倍后，支付回调的延迟概率上升
 *       （渠道侧也有压力），可能出现「用户付了钱但回调还没到，
 *       兜底任务把订单关了」的严重事故。
 *       <b>应对</b>：① 扫描前先查支付流水表，
 *       排除「有支付中/成功流水」的订单；
 *       ② 兜底任务的宽限期设为「expire_time + 2 分钟」，
 *       给回调留出缓冲时间。</li>
 *   <li><b>再次是回补库存的 Redis 操作量</b>。
 *       每次超时关闭要执行 2 次 Redis Lua（回补库存 + 释放额度）。
 *       10 万单积压时会瞬间产生 20 万次 Lua 调用，打满 Redis。
 *       <b>应对</b>：限制单轮处理量（本项目 LIMIT 200），
 *       让 Redis 有喘息时间；或把回补操作合并成一个 Lua 脚本。</li>
 * </ol>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Component
@RequiredArgsConstructor
    // 【这个类在干嘛】超时订单的「兜底扫描」任务 —— 超时取消双保险中的第二道。
    //   ① 第一道保险是 MQ 延时消息（队列级 TTL + DLX）：订单创建时就投一条 15 分钟后的延时消息，
    //      到点由 OrderTimeoutConsumer 取消订单。它的问题是【消息可能丢】（MQ 宕机、队列被误删等）。
    //   ② 第二道就是本任务：每 60 秒扫一次「状态=待支付 且 已过期」的订单，把漏掉的补上。
    //   ③ 为什么要「双」：单靠延时消息，丢一条就意味着那个用户的名额被永久占用（库存泄漏）；
    //      单靠定时扫描，取消动作最坏要延迟 60 秒 —— 两者结合才能又准又不漏。
public class OrderTimeoutFallbackTask {

    private final ReservationOrderMapper reservationOrderMapper;
    private final ReservationOrderService reservationOrderService;

    /**
     * 单批处理条数。
     * <p>⚠️ 必须限制：积压 10 万单时一次全查会 OOM，
     * 且会产生 20 万次 Redis 调用打满 Redis。</p>
     */
    private static final int BATCH_SIZE = 200;

    /**
     * 扫描并关闭超时订单（每 1 分钟一次）。
     */
    // 【这个定时任务在干嘛】每 60 秒执行一次；initialDelay 30 秒是等应用启动完成后再开始跑。
    //   ① 为什么用 fixedDelay 而不是 fixedRate：fixedDelay 是「上一次执行结束后再等 60 秒」，
    //      保证任务不会和自己重叠（订单多了以后单次扫描可能超过 60 秒，fixedRate 会让多轮扫描叠加压库）；
    //   ② 为什么不用 1 秒这种高频：超时取消不是实时性要求高的操作（用户已经等了 15 分钟），
    //      60 秒的兜底粒度足够，同时把数据库压力降到最低。
    @Scheduled(fixedDelay = 60_000L, initialDelay = 30_000L)
        // 【这个方法在干嘛】扫描所有「已超时但还没关闭」的订单，逐个执行取消。
    //   ① 扫描条件用的是索引 idx_status_expire(status, expire_time)：等值列在前、范围列在后，
    //      这样能直接走索引定位，而不是全表扫；
    //   ② 取的时候会带 LIMIT（批量上限）：一次扫太多会长时间占用连接、拉长事务，
    //      剩下的下一轮继续处理 —— 这是「大任务分片」的基本做法。
    //   ③ ⚠️ 为什么本任务可以自动执行取消，而对账任务只报警不自动修：
    //      超时取消有明确业务规则（过了支付截止时间就该关单），而对账涉及「以哪边为准」的判断，必须人工决策。
    public void scanTimeoutOrders() {
        List<ReservationOrder> timeoutOrders;
        try {
            timeoutOrders = reservationOrderMapper.selectTimeoutOrders(LocalDateTime.now(), BATCH_SIZE);
        } catch (Exception e) {
            log.error("[超时兜底] 查询超时订单失败", e);
            return;
        }

        if (timeoutOrders.isEmpty()) {
            return;
        }

        log.info("[超时兜底] 发现 {} 个超时未支付订单", timeoutOrders.size());

        int successCount = 0;
        int skipCount = 0;
        for (ReservationOrder order : timeoutOrders) {
            try {
                // 复用与 MQ 消费者完全相同的处理逻辑 ——
                // 保证两条路径的行为一致，且都靠状态 CAS 幂等
                reservationOrderService.handleOrderTimeout(OrderTimeoutMessage.of(
                        order.getId(),
                        order.getOrderNo(),
                        order.getUserId(),
                        order.getSessionId(),
                        order.getTicketTypeId(),
                        order.getQuantity(),
                        order.getExpireTime(),
                        null,
                        // ⚠️ source=2 表示「定时兜底任务触发」，用于监控
                        //    「兜底占比」——若兜底占比很高，说明延时消息机制有问题
                        2));
                successCount++;
            } catch (Exception e) {
                // ⚠️ 单个订单失败不能影响整批
                skipCount++;
                log.error("[超时兜底] 处理单个订单失败，继续处理下一个: orderNo={}",
                        order.getOrderNo(), e);
            }
        }

        log.info("[超时兜底] 本轮处理完成：成功 {} 个，失败 {} 个（总 {} 个）",
                successCount, skipCount, timeoutOrders.size());
    }
}
