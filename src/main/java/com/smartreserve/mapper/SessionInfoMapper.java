package com.smartreserve.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.smartreserve.entity.SessionInfo;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 场次 Mapper
 *
 * <p><b>职责</b>：场次的持久化操作，含<b>放票扫描</b>与<b>缓存预热查询</b>两条核心 SQL。</p>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Mapper
public interface SessionInfoMapper extends BaseMapper<SessionInfo> {

    /**
     * <b>扫描待放票的场次</b> —— 放票定时任务使用（每 10 秒执行一次）。
     *
     * <p>把 {@code status=20 已发布} 且已到放票时间的场次置为
     * {@code status=30 放票中}，随后触发库存预热。</p>
     *
     * <p><b>⚠️ 为什么用 CAS 更新而不是「先查再改」</b>：
     * 多实例部署时，每个实例的定时任务都会执行这个扫描。
     * 若用「先查再改」，两个实例会同时读到同一个待放票场次，
     * 双双执行预热逻辑 → <b>库存被预热两次</b>（Redis 库存翻倍 → 超卖）。
     * CAS 保证只有一个实例能成功更新状态。</p>
     *
     * <p><b>⚠️ 索引</b>：{@code idx_status_sale_start(status, sale_start_time)}。
     * 该任务每 10 秒跑一次，必须走索引，否则全表扫描会持续消耗 DB 资源。</p>
     *
     * @param now 当前时间
     * @return 需要放票的场次列表
     */
    @Select("""
            SELECT id, session_no, title, sale_start_time, sale_end_time, total_stock, per_user_limit
            FROM t_session
            WHERE status = 20
              AND sale_start_time <= #{now}
              AND deleted = 0
            ORDER BY sale_start_time ASC
            LIMIT 100
            """)
    List<SessionInfo> selectSessionsToGoOnSale(@Param("now") LocalDateTime now);

    /**
     * <b>CAS 更新场次状态</b>。
     *
     * <p>⚠️ 用于「已发布 → 放票中」等状态流转，
     * 保证多实例定时任务下只有一个能成功。</p>
     *
     * @param sessionId  场次 ID
     * @param fromStatus 期望的当前状态
     * @param toStatus   目标状态
     * @return 影响行数。0 表示已被其他实例处理
     */
    @Update("""
            UPDATE t_session
            SET status = #{toStatus},
                version = version + 1,
                update_time = NOW()
            WHERE id = #{sessionId}
              AND status = #{fromStatus}
              AND deleted = 0
            """)
    int updateStatusCas(@Param("sessionId") Long sessionId,
                        @Param("fromStatus") Integer fromStatus,
                        @Param("toStatus") Integer toStatus);

    /**
     * <b>扫描已结束的场次</b> —— 结束态维护任务使用。
     *
     * <p>⚠️ <b>必须查出 {@code status} 字段，不能省。</b>
     * 调用方 {@code SessionSaleTask.finishExpiredSessions()} 拿
     * {@code session.getStatus()} 作为 CAS 更新的「旧值」。
     * 若本查询漏查 status，实体里的该字段为 null，生成的 SQL 会变成
     * {@code UPDATE ... WHERE status = NULL} —— 而 MySQL 中 {@code = NULL}
     * 恒为 false（NULL 比较结果是 UNKNOWN，要判空必须用 {@code IS NULL}），
     * 于是影响行数恒为 0，场次永远无法置为「已结束」，
     * 且因为调用方写的是 {@code if (rows > 0) log(...)}，失败路径连日志都没有
     * —— 典型的「静默失败」。</p>
     *
     * <p>注：{@code WHERE} 条件允许 status 取 20/30/40 三种值，
     * 因此调用方<b>不能</b>用某个固定常量替代 {@code session.getStatus()}，
     * 必须依赖本查询把 status 带出来。</p>
     *
     * @param now 当前时间
     * @return 应置为「已结束」的场次列表
     */
    @Select("""
            SELECT id, session_no, status
            FROM t_session
            WHERE status IN (20, 30, 40)
              AND end_time < #{now}
              AND deleted = 0
            LIMIT 100
            """)
    List<SessionInfo> selectSessionsToFinish(@Param("now") LocalDateTime now);
}
