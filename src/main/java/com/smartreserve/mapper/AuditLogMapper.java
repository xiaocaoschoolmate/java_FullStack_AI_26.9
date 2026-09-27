package com.smartreserve.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.smartreserve.entity.AuditLog;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 操作审计日志 Mapper
 *
 * <p><b>职责</b>：审计日志的写入与查询。</p>
 *
 * <p><b>⚠️ 设计约束：本 Mapper 只提供「写入」与「查询」，不提供删除</b></p>
 * <ul>
 *   <li>审计日志的价值建立在「不可篡改」之上。
 *       如果业务代码能删除它，那它在纠纷场景下就没有证据效力了。</li>
 *   <li>虽然继承了 {@code BaseMapper}（因而有 {@code deleteById} 等方法），
 *       但<b>团队约定禁止调用</b>。真正严格的实现应该是
 *       「数据库账号只授予 INSERT + SELECT 权限」，从物理层面禁止删除。</li>
 *   <li>⚠️ 这与「订单表逻辑删除」是同一个思路的延伸：
 *       <b>越是关键的数据，越要在物理层面限制操作。</b></li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>为什么审计日志不用逻辑删除</b>：逻辑删除意味着「可以标记为已删除」，
 *       而审计日志不应该有「删除」这个概念。本项目为了与 BaseEntity 结构一致
 *       保留了 deleted 字段，但业务上永不置 1。</li>
 *   <li><b>归档策略</b>：审计日志是只增不减的表，必须有归档机制
 *       （如 6 个月前的数据转冷存储或导出到对象存储），
 *       否则会无限膨胀，拖慢查询。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Mapper
public interface AuditLogMapper extends BaseMapper<AuditLog> {

    /**
     * 按操作对象查询审计记录（排查「这个场次被谁改过」）。
     *
     * <p>⚠️ 走索引 {@code idx_target(target_type, target_id)}。</p>
     *
     * @param targetType 对象类型
     * @param targetId   对象 ID
     * @param limit      查询条数上限
     * @return 审计记录列表（按时间倒序）
     */
    @Select("""
            SELECT *
            FROM t_audit_log
            WHERE target_type = #{targetType}
              AND target_id = #{targetId}
            ORDER BY create_time DESC
            LIMIT #{limit}
            """)
    List<AuditLog> selectByTarget(@Param("targetType") String targetType,
                                  @Param("targetId") Long targetId,
                                  @Param("limit") int limit);

    /**
     * 按操作人查询审计记录（排查「这个人干了什么」）。
     *
     * @param opsUserId 运营账号 ID
     * @param startTime 起始时间
     * @param endTime   结束时间
     * @return 审计记录列表
     */
    @Select("""
            SELECT *
            FROM t_audit_log
            WHERE ops_user_id = #{opsUserId}
              AND create_time >= #{startTime}
              AND create_time < #{endTime}
            ORDER BY create_time DESC
            LIMIT 500
            """)
    List<AuditLog> selectByOperator(@Param("opsUserId") Long opsUserId,
                                    @Param("startTime") LocalDateTime startTime,
                                    @Param("endTime") LocalDateTime endTime);

    /**
     * 统计指定时间段内的失败操作数（用于异常告警）。
     *
     * @param startTime 起始时间
     * @return 失败操作数
     */
    @Select("""
            SELECT COUNT(*)
            FROM t_audit_log
            WHERE result = 0
              AND create_time >= #{startTime}
            """)
    long countFailedSince(@Param("startTime") LocalDateTime startTime);
}
