package com.smartreserve.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.smartreserve.entity.AiDocumentChunk;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * 文档分块 Mapper
 *
 * <p><b>职责</b>：知识块的持久化操作，含<b>向量检索后的原文回查</b>。</p>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Mapper
public interface AiDocumentChunkMapper extends BaseMapper<AiDocumentChunk> {

    /**
     * <b>按向量 ID 批量回查原文</b> —— RAG 检索链路的关键一步。
     *
     * <p><b>完整检索链路</b>：</p>
     * <pre>
     *   用户提问 → 向量化 → 向量库检索 → 返回 [vectorId1, vectorId2, ...]
     *                                        ↓
     *                              本方法：按 vectorId 批量回查原文与元数据
     *                                        ↓
     *                              拼装 Prompt → LLM 生成回答
     * </pre>
     *
     * <p><b>⚠️ 为什么必须「批量」而不是循环单条查询</b>：
     * 召回 8 条就要查 8 次数据库，每次都是一次网络往返（约 0.5ms），
     * 累计 4ms。批量查只需 1 次往返。在高 QPS 下这个差异会被放大。</p>
     *
     * <p><b>⚠️ 为什么 {@code IN} 查询不会慢</b>：
     * ① 集合很小（≤ 50 个元素）；
     * ② {@code vector_id} 有索引；
     * ③ MySQL 对 {@code IN} 常量列表会做排序 + 二分查找优化。</p>
     *
     * @param vectorIds 向量 ID 列表
     * @return 知识块列表
     */
    // 声明下面这个方法是「查询」，并把 SQL 直接写在 Java 注解里（所以本项目不需要 XML）。
    // 三个双引号 """ 是 Java 15+ 的「文本块」语法：让多行 SQL 能直接换行书写，不用写成一大串 "..." + 拼接
    @Select("""
            <script>
            SELECT id, doc_id, doc_version, chunk_index, content, token_count, vector_id, metadata_json
            FROM t_ai_document_chunk
            WHERE status = 1
              AND deleted = 0
              AND vector_id IN
              <foreach collection="vectorIds" item="vid" open="(" separator="," close=")">
                  #{vid}
              </foreach>
            </script>
            """)
    List<AiDocumentChunk> selectByVectorIds(@Param("vectorIds") List<String> vectorIds);
    // 返回「知识块列表」，参数是一个字符串列表（向量 ID），@Param 给参数命名以便 SQL 引用

    /**
     * 查询某文档某版本的全部块（重建/回滚时使用）。
     *
     * <p>⚠️ 走索引 {@code idx_doc_id_version(doc_id, doc_version, chunk_index)}，
     * 三列覆盖可避免回表。</p>
     *
     * @param docId      文档 ID
     * @param docVersion 文档版本号
     * @return 知识块列表（按 chunk_index 正序）
     */
    //注解式查询：按「文档 ID + 版本号」取该版本的所有分块
    @Select("""
            SELECT *
            FROM t_ai_document_chunk
            WHERE doc_id = #{docId}
              AND doc_version = #{docVersion}
              AND deleted = 0
            ORDER BY chunk_index ASC
            """)
    //   WHERE doc_id = ? —— 定位到某篇文档
    //   AND doc_version = ? —— 再定位到某个版本（同一文档会有多个版本，重建时 v1、v2 共存）
    //   AND deleted = 0 —— 排除逻辑删除的数据
    //   ORDER BY chunk_index ASC —— 按块序号升序返回，保证拼 Prompt 时上下文顺序与原文一致
    //   ⚠️ ASC 是默认排序方向，写出来只是为了「一眼看出是升序」，属于冗余但无害的写法
    List<AiDocumentChunk> selectByDocVersion(@Param("docId") Long docId,
                                             @Param("docVersion") Integer docVersion);
    //传文档 ID + 版本号，返回该版本的全部分块

    /**
     * <b>失效旧版本的所有块</b> —— 切换版本后调用。
     *
     * <p>⚠️ 注意这里是「置为失效」而不是「物理删除」：
     * 保留旧版本的块是为了<b>支持一键回滚</b>。
     * 若将来确认不再需要回滚，再由归档任务清理。</p>
     *
     * @param docId       文档 ID
     * @param keepVersion 要保留的版本号（当前生效版本）
     * @return 影响行数
     */
    // 声明这是「更新语句」：把旧版本的块批量置为失效
    @Update("""
            UPDATE t_ai_document_chunk
            SET status = 0,
                version = version + 1,
                update_time = NOW()
            WHERE doc_id = #{docId}
              AND doc_version != #{keepVersion}
              AND status = 1
              AND deleted = 0
            """)
    // 【这段 SQL 在干嘛】
    //   UPDATE t_ai_document_chunk —— 要改的是分块表
    //   SET status = 0   —— 置为「失效」：检索时 WHERE status = 1 就查不到旧版本的块了（这就是不回滚也能保证检索正确的关键）
    //   version = version + 1 —— 乐观锁/版本号自增：每次更新都递增，防止并发覆盖
    //   update_time = NOW() —— 记录更新时间，便于排查
    //   WHERE doc_id = ? AND doc_version != ? —— 只动「除当前生效版本以外」的版本
    //   AND status = 1 —— 已经失效的不用再改（幂等：重复执行不会重复自增版本号）
    //   AND deleted = 0 —— 逻辑删除的数据不动
    int invalidateOtherVersions(@Param("docId") Long docId,
                                @Param("keepVersion") Integer keepVersion);
    // 【这行代码在干嘛】返回 int —— 影响行数。调用方通过它判断「到底有没有旧版本被失效」

    /**
     * 统计某文档某版本的有效块数量（用于切换前的完整性校验）。
     *
     * <p><b>为什么需要这个校验</b>：切换版本前必须确认新版本的块
     * 全部写入成功。若数量少于预期就切换，会导致知识库内容不完整
     * ——用户提问时检索不到本应存在的知识。</p>
     *
     * @param docId      文档 ID
     * @param docVersion 文档版本号
     * @return 有效块数量
     */
    // 【这行代码在干嘛】声明查询：数一个版本里有多少「有效块」，用于版本切换前的完整性校验
    @Select("""
            SELECT COUNT(*)
            FROM t_ai_document_chunk
            WHERE doc_id = #{docId}
              AND doc_version = #{docVersion}
              AND status = 1
              AND deleted = 0
            """)
    // 【这段 SQL 在干嘛】
    //   SELECT COUNT(*) —— 不取具体行，只要一个数字（计数），数据量最小
    //   WHERE doc_id = ? AND doc_version = ? —— 锁定「某文档的某版本」
    //   AND status = 1 AND deleted = 0 —— 只数有效、未删除的块
    //   ⚠️ 为什么不用 SELECT * 再在 Java 里 .size()：把全部行（含 content 正文）拉到内存再计数，纯浪费 IO 和带宽
    int countEffectiveByVersion(@Param("docId") Long docId,
                                @Param("docVersion") Integer docVersion);
    // 【这行代码在干嘛】返回 int —— 有效块数量，调用方拿它跟「预期块数」比对决定是否允许切版本
}