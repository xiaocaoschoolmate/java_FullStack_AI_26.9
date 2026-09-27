package com.smartreserve.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.smartreserve.entity.AiDocument;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * AI 知识文档 Mapper
 *
 * <p><b>职责</b>：知识文档的持久化操作，含<b>版本原子切换</b>这条关键 SQL。</p>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Mapper
public interface AiDocumentMapper extends BaseMapper<AiDocument> {

    /**
     * <b>原子切换生效版本</b> —— 文档重建完成后的最后一步。
     *
     * <p><b>这是「蓝绿发布」思想在数据层面的应用</b>：
     * 新版本的 chunk 已全部写完（不可见），此时把 {@code current_version}
     * 指向新版本，实现「瞬间切换、零停机、可回滚」。</p>
     *
     * <p><b>⚠️ 为什么必须有 {@code doc_version = #{newVersion}} 条件</b>：
     * 防止「并发重建」导致版本错乱。若期间又有人触发了重建
     * （{@code doc_version} 已递增到更高版本），
     * 本次切换的影响行数会是 0，从而放弃切换，避免把旧版本误设为生效版本。</p>
     *
     * <p><b>⚠️ 索引</b>：走主键，且条件中的 {@code doc_version} 是行内字段，无额外索引需求。</p>
     *
     * @param docId      文档 ID
     * @param newVersion 要切换到的版本号
     * @return 影响行数。0 表示文档已被并发修改，本次切换作废
     */
    @Update("""
            UPDATE t_ai_document
            SET current_version = #{newVersion},
                chunk_count = #{chunkCount},
                status = 30,
                error_msg = NULL,
                version = version + 1,
                update_time = NOW()
            WHERE id = #{docId}
              AND doc_version = #{newVersion}
              AND deleted = 0
            """)
    int switchVersionCas(@Param("docId") Long docId,
                         @Param("newVersion") int newVersion,
                         @Param("chunkCount") int chunkCount);

    /**
     * <b>递增文档版本号</b> —— 触发重建时调用。
     *
     * <p>用 {@code doc_version = doc_version + 1} 这种「读-改-写合一」的写法，
     * 避免「先查出旧版本号、再加一、再写回」的并发问题。</p>
     *
     * @param docId 文档 ID
     * @return 影响行数
     */
    @Update("""
            UPDATE t_ai_document
            SET doc_version = doc_version + 1,
                status = 10,
                error_msg = NULL,
                version = version + 1,
                update_time = NOW()
            WHERE id = #{docId}
              AND deleted = 0
            """)
    int incrementVersion(@Param("docId") Long docId);

    /**
     * 查询指定状态的文档（运营后台查看处理失败的文档）。
     *
     * @param status 处理状态
     * @return 文档列表
     */
    @Select("""
            SELECT *
            FROM t_ai_document
            WHERE status = #{status}
              AND deleted = 0
            ORDER BY create_time DESC
            LIMIT 100
            """)
    List<AiDocument> selectByStatus(@Param("status") Integer status);

    /**
     * 查询所有已生效的文档（用于知识库概览）。
     *
     * @return 已生效文档列表
     */
    @Select("""
            SELECT id, title, doc_version, current_version, chunk_count, create_time
            FROM t_ai_document
            WHERE status = 30
              AND deleted = 0
            ORDER BY update_time DESC
            """)
    List<AiDocument> selectEffectiveDocuments();
}
