package com.smartreserve.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.smartreserve.entity.DailyStat;
import com.smartreserve.vo.admin.DashboardTotalsVO;
import com.smartreserve.vo.admin.TopSessionRowVO;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDate;
import java.util.List;

/**
 * 预聚合统计 Mapper（t_daily_stat）。
 *
 * <p><b>⚠️ 读写职责分离（这是本类最重要的设计）</b></p>
 * <ul>
 *   <li><b>写</b>（{@link #upsert}）：只由 {@code DailyStatRollupTask} 调用，
 *       它才有权扫描业务表做聚合。</li>
 *   <li><b>读</b>（{@link #selectGlobalRange} / {@link #selectTopSessions}）：
 *       只由运营看板服务调用，<b>永不碰业务表</b>。
 *       否则看板一卡，抢票跟着卡。</li>
 * </ul>
 *
 * <p><b>为什么 upsert 要显式写 id</b>：
 * 全局配置 {@code id-type: ASSIGN_ID} 只对 MyBatis-Plus 的 {@code insert()} 生效，
 * 手写 {@code @Insert} 不会自动填主键，所以由调用方用雪花算法生成后传入。
 * {@code ON DUPLICATE KEY UPDATE} 命中唯一索引时不会更新 id，主键保持稳定。</p>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Mapper
public interface DailyStatMapper extends BaseMapper<DailyStat> {

    /**
     * 幂等写入/覆盖一条预聚合记录。
     *
     * <p>⚠️ 用「覆盖」而不是「累加」：任务重跑、重启补偿、人工重算都不该把数字翻倍。
     * 唯一索引 {@code uk_stat_date_session(stat_date, session_id)} 是幂等的物理保证。</p>
     */
    @Insert("""
            INSERT INTO t_daily_stat
                (id, stat_date, session_id, pv, uv, order_cnt, paid_cnt, paid_amount_cent,
                 cancel_cnt, refund_cnt, waitlist_cnt, ai_qa_cnt, ai_resolve_rate,
                 create_time, update_time, deleted, version)
            VALUES
                (#{id}, #{statDate}, #{sessionId}, #{pv}, #{uv}, #{orderCnt}, #{paidCnt}, #{paidAmountCent},
                 #{cancelCnt}, #{refundCnt}, #{waitlistCnt}, #{aiQaCnt}, #{aiResolveRate},
                 NOW(), NOW(), 0, 0)
            ON DUPLICATE KEY UPDATE
                order_cnt        = VALUES(order_cnt),
                paid_cnt         = VALUES(paid_cnt),
                paid_amount_cent = VALUES(paid_amount_cent),
                cancel_cnt       = VALUES(cancel_cnt),
                refund_cnt       = VALUES(refund_cnt),
                waitlist_cnt     = VALUES(waitlist_cnt),
                ai_qa_cnt        = VALUES(ai_qa_cnt),
                ai_resolve_rate  = VALUES(ai_resolve_rate),
                update_time      = NOW()
            """)
    int upsert(DailyStat stat);

    /**
     * 全局累计（看板顶部卡片）。
     * <p>只查 {@code session_id = 0} 的全局行并求和，避免与场次明细行重复计算。</p>
     */
    @Select("""
            SELECT
                COALESCE(SUM(order_cnt), 0)        AS totalOrders,
                COALESCE(SUM(paid_amount_cent), 0) AS totalRevenueCent,
                COALESCE(SUM(ai_qa_cnt), 0)        AS totalAiChats
            FROM t_daily_stat
            WHERE deleted = 0
              AND session_id = 0
            """)
    DashboardTotalsVO selectGlobalTotals();

    /**
     * 某日期区间的全局每日数据（趋势图）。
     */
    @Select("""
            SELECT *
            FROM t_daily_stat
            WHERE deleted = 0
              AND session_id = 0
              AND stat_date BETWEEN #{startDate} AND #{endDate}
            ORDER BY stat_date
            """)
    List<DailyStat> selectGlobalRange(@Param("startDate") LocalDate startDate,
                                     @Param("endDate") LocalDate endDate);

    /**
     * 热门场次 TOP N（按下单量降序）。
     * <p>只扫预聚合表，几十行级别；场次标题由服务层批量回查，避免 join 业务表。</p>
     */
    @Select("""
            SELECT
                session_id                       AS sessionId,
                COALESCE(SUM(order_cnt), 0)      AS orderCnt,
                COALESCE(SUM(paid_amount_cent), 0) AS paidAmountCent
            FROM t_daily_stat
            WHERE deleted = 0
              AND session_id <> 0
              AND stat_date >= #{startDate}
            GROUP BY session_id
            ORDER BY orderCnt DESC
            LIMIT #{limit}
            """)
    List<TopSessionRowVO> selectTopSessions(@Param("startDate") LocalDate startDate,
                                           @Param("limit") int limit);
}