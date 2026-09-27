package com.smartreserve.task;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.smartreserve.entity.DailyStat;
import com.smartreserve.mapper.DailyStatMapper;
import com.smartreserve.mapper.StatSourceMapper;
import com.smartreserve.vo.admin.DailyStatRowVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 预聚合统计任务 —— 把业务表的明细数据按天汇总进 t_daily_stat。
 *
 * <p><b>为什么需要它</b>：运营看板如果每次实时 SUM 订单表，
 * 数据量大后会与抢票请求争抢数据库资源（详见 {@link DailyStat} 类注释）。
 * 把聚合这活儿挪到定时任务里，看板查询就退化为「查几十行预聚合记录」。</p>
 *
 * <p><b>一、为什么重复汇总「最近 N 天」而不是只汇总昨天</b></p>
 * <ul>
 *   <li><b>今天的数据还在变</b>：订单会持续支付/取消，只汇总一次必然过时，
 *       所以当天的行必须反复覆盖刷新。</li>
 *   <li><b>自愈能力</b>：昨天 00:00 那次任务若因重启/异常没跑成，
 *       第二天再汇总时会一并补上，不需要人工介入。</li>
 *   <li>代价是每次多扫几天数据 —— 用 {@code ROLLUP_DAYS} 控制上限即可。</li>
 * </ul>
 *
 * <p><b>二、幂等性（最关键）</b>：写入一律走
 * {@code INSERT ... ON DUPLICATE KEY UPDATE}（{@link DailyStatMapper#upsert}），
 * <b>覆盖而非累加</b>。所以任务重跑、并发跑、人工触发都不会把数字翻倍 ——
 * 唯一索引 {@code uk_stat_date_session} 是物理保证。</p>
 *
 * <p><b>三、尚不完整的指标（诚实标注）</b></p>
 * <table border="1">
 *   <tr><th>字段</th><th>现状</th></tr>
 *   <tr><td>{@code order_cnt / paid_cnt / paid_amount_cent / cancel_cnt / refund_cnt}</td>
 *       <td>✅ 已从 t_reservation_order 汇总</td></tr>
 *   <tr><td>{@code ai_qa_cnt / ai_resolve_rate}</td>
 *       <td>⚠️ 恒为 0：AI 问答消息表（t_ai_chat_message）目前没有落库写入，
 *           属 README「未完成缺口 #5」，待该功能补齐后在此汇总</td></tr>
 *   <tr><td>{@code pv / uv / waitlist_cnt}</td>
 *       <td>⚠️ 暂未接入：pv/uv 需要埋点，候补量需要查 t_waitlist（可后续扩展）</td></tr>
 * </table>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Component
@RequiredArgsConstructor
    // 【这个类在干嘛】把业务表的明细数据按天汇总进预聚合表 t_daily_stat，供运营看板直接读取。
    //   ① 为什么需要它：看板若每次实时 SUM 订单表，数据量大后会与抢票请求争抢数据库资源；
    //      把聚合挪到定时任务里，看板查询就退化成「查几十行预聚合记录」，恒定毫秒级；
    //   ② 这也是全项目【唯一允许扫描订单表做统计】的地方 —— 其他任何地方都只读预聚合表。
public class DailyStatRollupTask {

    /**
     * 每次汇总覆盖的天数（含今天）。
     * <p>取值权衡：太小 → 任务漏跑一天就留下永久空洞；
     * 太大 → 每次扫描的订单行数上升。30 天对 MVP 规模是安全区间。</p>
     */
    // 【这个常量在干嘛】每次汇总覆盖的天数（含今天）：30 天。
    //   ① 为什么不是「只算昨天」：今天的数据还在变（订单持续支付/取消），必须反复覆盖刷新；
    //      而且昨天那次任务若因重启漏跑，第二天汇总时会一并补上，具备自愈能力；
    //   ② 为什么取 30 而不是更大：太小则漏跑一天就留下永久空洞；太大则每次扫描的行数上升。
    //      30 天对 MVP 规模是安全区间。
    private static final int ROLLUP_DAYS = 30;

    private final StatSourceMapper statSourceMapper;
    private final DailyStatMapper dailyStatMapper;

    /**
     * 汇总入口。
     * <p>5 分钟一次、启动后 1 分钟先跑一次 —— 让看板在应用启动后很快就有数据，
     * 而不是等第一个 5 分钟周期。</p>
     */
    // 【这个定时任务在干嘛】每 5 分钟执行一次汇总（启动后 60 秒先跑一次）。
    //   ① 为什么启动后要「先跑一次」：让看板在应用启动后很快就有数据，而不是干等第一个 5 分钟周期；
    //   ② 为什么用 fixedDelay：本次汇总没结束不会启动下一轮，避免多轮汇总叠加压库；
    //   ③ 5 分钟的周期决定了看板数据的最大滞后时间 —— 这是「看板看趋势、不需要实时」的刻意取舍。
    @Scheduled(fixedDelay = 300_000L, initialDelay = 60_000L)
    public void rollup() {
        long start = System.currentTimeMillis();
        LocalDate today = LocalDate.now();
        LocalDate from = today.minusDays(ROLLUP_DAYS - 1L);

        int days = 0;
        int rows = 0;
        for (LocalDate date = from; !date.isAfter(today); date = date.plusDays(1)) {
            rows += rollupOneDay(date);
            days++;
        }
        log.info("[统计汇总] 完成：汇总 {} 天、写入/更新 {} 行，耗时 {}ms",
                days, rows, System.currentTimeMillis() - start);
    }

    /**
     * 汇总某一天：先写「每个场次一行」，再写「全局汇总一行」。
     *
     * @return 本次写入的行数（场次行 + 1 行全局）
     */
    // 【这个方法在干嘛】汇总「某一天」的数据：先写每个场次各一行，再写一行全局汇总。
    //   ① 为什么要分「场次明细行」和「全局行」两种：看板的趋势图读全局行（session_id=0），
    //      热门场次排行读场次明细行 —— 一份数据支撑两种视图，不用查两遍订单表；
    //   ② 单日失败不影响其它日期：内部有 try/catch，汇总失败只记 ERROR 并跳过这一天（统计是旁路能力，
    //      绝不能因为它把应用搞挂）。
    public int rollupOneDay(LocalDate date) {
        LocalDateTime start = date.atStartOfDay();
        LocalDateTime end = date.plusDays(1).atStartOfDay();

        List<DailyStatRowVO> rows;
        try {
            rows = statSourceMapper.aggregateOrdersBySession(start, end);
        } catch (Exception e) {
            // ⚠️ 单日失败不影响其它日期：统计是旁路能力，绝不能因为它把应用搞挂
            log.error("[统计汇总] 查询失败，跳过 date={}", date, e);
            return 0;
        }

        long totalOrder = 0L;
        long totalPaid = 0L;
        long totalAmount = 0L;
        long totalCancel = 0L;
        long totalRefund = 0L;

        for (DailyStatRowVO row : rows) {
            long orderCnt = nullToZero(row.getOrderCnt());
            long paidCnt = nullToZero(row.getPaidCnt());
            long amountCent = nullToZero(row.getPaidAmountCent());
            long cancelCnt = nullToZero(row.getCancelCnt());
            long refundCnt = nullToZero(row.getRefundCnt());

            upsert(date, row.getSessionId(), orderCnt, paidCnt, amountCent, cancelCnt, refundCnt);

            totalOrder += orderCnt;
            totalPaid += paidCnt;
            totalAmount += amountCent;
            totalCancel += cancelCnt;
            totalRefund += refundCnt;
        }

        // 全局汇总行（session_id = 0），看板顶部卡片与趋势图读的就是它
        upsert(date, DailyStat.GLOBAL_SESSION_ID,
                totalOrder, totalPaid, totalAmount, totalCancel, totalRefund);

        return rows.size() + 1;
    }

    /**
     * 写入一行预聚合数据。
     *
     * <p>⚠️ 主键必须在这里用雪花算法生成：手写 {@code @Insert} 不走
     * MyBatis-Plus 的 {@code ASSIGN_ID} 自动填充。生成出来的 id 只在
     * 「该日期该场次首次入库」时生效，后续 upsert 命中唯一索引不会改主键。</p>
     */
    private void upsert(LocalDate date, long sessionId,
                        long orderCnt, long paidCnt, long amountCent,
                        long cancelCnt, long refundCnt) {
        DailyStat stat = new DailyStat();
        stat.setId(IdWorker.getId());
        stat.setStatDate(date);
        stat.setSessionId(sessionId);
        stat.setPv(0);
        stat.setUv(0);
        stat.setOrderCnt((int) orderCnt);
        stat.setPaidCnt((int) paidCnt);
        stat.setPaidAmountCent(amountCent);
        stat.setCancelCnt((int) cancelCnt);
        stat.setRefundCnt((int) refundCnt);
        stat.setWaitlistCnt(0);
        // ⚠️ 待补：AI 问答量需 t_ai_chat_message 落库后才可统计
        stat.setAiQaCnt(0);
        stat.setAiResolveRate(BigDecimal.ZERO);

        // 【这行代码在干嘛】把一天的汇总结果写入预聚合表（upsert = 有则更新、无则插入）。
    //   ① ⚠️ 关键设计：是【覆盖】而不是【累加】。任务重跑、重启补偿、人工重算都不会把数字翻倍；
    //      幂等的物理保证是唯一索引 uk_stat_date_session(stat_date, session_id)；
    //   ② 主键 id 用雪花算法现场生成：手写 @Insert 不走 MyBatis-Plus 的自动填充，所以由调用方生成后传入；
    //      命中唯一索引冲突时不会更新 id，主键保持稳定；
    //   ③ ⚠️ 诚实标注：ai_qa_cnt 目前恒为 0 —— 因为 AI 问答消息表还没有落库写入（README 缺口 #5），
    //      pv/uv/候补量也暂未接入。代码里没有假装这些指标已经实现。
        dailyStatMapper.upsert(stat);
    }

    private static long nullToZero(Long value) {
        return value == null ? 0L : value;
    }
}
