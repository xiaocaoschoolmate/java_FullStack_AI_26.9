package com.smartreserve.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.smartreserve.entity.IdempotentRecord;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * 幂等记录 Mapper
 *
 * <p><b>职责</b>：幂等标记的持久化查询（写入依赖唯一索引冲突捕获，无需自定义 SQL）。</p>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Mapper
public interface IdempotentRecordMapper extends BaseMapper<IdempotentRecord> {

    /**
     * 按业务类型 + 幂等键查询已有记录。
     *
     * <p><b>使用场景</b>：Redis 幂等判定为「已存在」时，
     * 从 DB 取出首次执行的<b>结果</b>并原样返回给调用方 ——
     * 这样用户连点两次会看到同一个订单号，而不是「请勿重复提交」的错误。</p>
     *
     * <p>⚠️ 走唯一索引 {@code uk_biz_type_key}，查询是索引唯一扫描，极快。</p>
     *
     * @param bizType 业务类型
     * @param bizKey  幂等键
     * @return 幂等记录，不存在时返回 null
     */
    @Select("""
            SELECT *
            FROM t_idempotent_record
            WHERE biz_type = #{bizType}
              AND biz_key = #{bizKey}
              AND deleted = 0
            """)
    IdempotentRecord selectByBizKey(@Param("bizType") String bizType,
                                    @Param("bizKey") String bizKey);
}
