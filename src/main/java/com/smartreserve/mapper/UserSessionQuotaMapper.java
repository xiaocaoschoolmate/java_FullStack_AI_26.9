package com.smartreserve.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.smartreserve.entity.UserSessionQuota;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

/**
 * 用户-场次限购额度 Mapper
 *
 * <p><b>职责</b>：限购额度的原子占用与释放，是限购规则的<b>数据库侧权威实现</b>。</p>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Mapper
public interface UserSessionQuotaMapper extends BaseMapper<UserSessionQuota> {

    /**
     * <b>原子占用限购额度</b> —— 与库存扣减同源的「悲观校验 + 原子更新」思路。
     *
     * <p><b>为什么不能「先 SELECT 查已用数量，再判断，再 UPDATE」</b>：</p>
     * <pre>
     *   ❌ 用户快速连点两次（限购 2 张，每次买 2 张）：
     *      请求A: SELECT used_count → 0，0 + 2 &lt;= 2 ✓ 通过
     *      请求B: SELECT used_count → 0，0 + 2 &lt;= 2 ✓ 通过   ← 都读到了 0
     *      → 两次都成功，用户买了 4 张，限购失效
     *
     *   ✅ 条件更新：
     *      InnoDB 行锁保证两个 UPDATE 串行。
     *      请求B 执行时 used_count 已是 2，2 + 2 &gt; 2 → WHERE 不满足 → 影响行数 0
     * </pre>
     *
     * <p>⚠️ 该方法依赖唯一索引 {@code uk_user_session(user_id, session_id)} 存在，
     * 且<b>记录必须预先存在</b>（首次预约时先 INSERT，再 UPDATE）。
     * 若记录不存在，影响行数为 0，调用方需走「先插入再更新」的逻辑。</p>
     *
     * @param userId    用户 ID
     * @param sessionId 场次 ID
     * @param quantity  本次预约数量
     * @return 影响行数。0 表示超出限购或记录不存在
     */
    @Update("""
            UPDATE t_user_session_quota
            SET used_count = used_count + #{quantity},
                version = version + 1,
                update_time = NOW()
            WHERE user_id = #{userId}
              AND session_id = #{sessionId}
              AND used_count + #{quantity} <= limit_count
              AND deleted = 0
            """)
    int occupyQuota(@Param("userId") Long userId,
                    @Param("sessionId") Long sessionId,
                    @Param("quantity") int quantity);

    /**
     * <b>释放限购额度</b> —— 订单取消/超时/退款时调用。
     *
     * <p>⚠️ 下界保护 {@code used_count >= #{quantity}} 防止计数变成负数：
     * 释放动作可能被多处触发（用户取消 + 超时任务撞车），
     * 若重复释放会把计数减成负数，导致限购彻底失效。</p>
     *
     * <p>⚠️ 调用时机：必须在「订单状态 CAS 成功」之后，
     * 且与 CAS 在同一事务内，保证「状态变更」与「额度释放」要么都成功要么都失败。</p>
     *
     * @param userId    用户 ID
     * @param sessionId 场次 ID
     * @param quantity  释放数量
     * @return 影响行数
     */
    @Update("""
            UPDATE t_user_session_quota
            SET used_count = used_count - #{quantity},
                version = version + 1,
                update_time = NOW()
            WHERE user_id = #{userId}
              AND session_id = #{sessionId}
              AND used_count >= #{quantity}
              AND deleted = 0
            """)
    int releaseQuota(@Param("userId") Long userId,
                     @Param("sessionId") Long sessionId,
                     @Param("quantity") int quantity);
}
