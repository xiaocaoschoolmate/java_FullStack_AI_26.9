package com.smartreserve.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.io.Serial;

/**
 * 文档分块实体（对应表 t_ai_document_chunk）
 *
 * <p><b>职责</b>：存储文档切分后的每一个知识块，是 RAG 检索的<b>最小单位</b>。</p>
 *
 * <p><b>核心设计决策：为什么向量不直接存在 MySQL</b></p>
 * <table border="1">
 *   <tr><th>维度</th><th>MySQL</th><th>专用向量库（Redis Stack / Milvus）</th></tr>
 *   <tr><td>索引支持</td><td>❌ MySQL 8 无原生向量索引，
 *       只能<b>暴力计算余弦相似度</b></td>
 *       <td>✅ HNSW / IVF 近似最近邻索引</td></tr>
 *   <tr><td>检索复杂度</td><td>O(N)，10 万个块需逐一计算</td><td>O(logN)</td></tr>
 *   <tr><td>实测耗时</td><td>10 万块规模下单次查询数百毫秒</td><td>毫秒级</td></tr>
 *   <tr><td>维度上限</td><td>需用 BLOB 存，无法建索引</td><td>原生支持高维向量</td></tr>
 * </table>
 * <p><b>职责分离方案（本项目采用）</b>：</p>
 * <pre>
 *   向量库：存 { vector_id : [0.12, -0.34, ...] }，负责「相似度检索」
 *   MySQL ：存 { chunk_id, content, vector_id, metadata }，负责「原文与元数据」
 *   检索流程：向量库返回 vector_id 列表 → 用 vector_id 回 MySQL 查原文
 * </pre>
 * <p><b>为什么还要回 MySQL 查原文</b>：向量库适合存向量与少量 payload，
 * 但存大段文本会显著增大索引体积、降低检索速度。
 * 更重要的是：<b>前端展示引用出处需要原文</b>（「来源：《体检须知》第 2 节」）。</p>
 *
 * <p><b>核心设计决策：为什么分块要设置 overlap（重叠）</b></p>
 * <pre>
 *   不重叠（错误示范）：
 *     块1: "...体检当天需要携带身份证、医保卡。请提前 30 分钟到达，"
 *     块2: "迟到超过 15 分钟视为放弃。空腹要求：前一天晚上 10 点后禁食..."
 *     → 用户问「体检要带什么」，命中块1，但「提前 30 分钟」这个答案
 *       恰好被切在块1末尾，语义不完整
 *
 *   有重叠（正确做法，overlap=128 token）：
 *     块1: "...携带身份证、医保卡。请提前 30 分钟到达，迟到超过 15 分钟视为放弃。"
 *     块2: "请提前 30 分钟到达，迟到超过 15 分钟视为放弃。空腹要求：..."
 *     → 关键信息在至少一个块中完整出现，检索不会漏
 * </pre>
 * <p>⚠️ 代价是存储与向量化的量增加约 {@code overlap/chunkSize} 比例
 * （128/512 = 25%）。这个代价完全值得。</p>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>{@code metadataJson}</b>：存储「标题路径」「页码」等结构化信息。
 *       用途：① 前端展示引用出处；② 支持「只在某个章节内检索」的过滤；
 *       ③ 按文档版本过滤（检索时只查 {@code currentVersion} 的块）。</li>
 *   <li><b>{@code tokenCount}</b>：用于控制 Prompt 的上下文预算。
 *       送入 LLM 的上下文有 token 上限，超了会被截断或报错，
 *       所以检索后要按 token 数贪心拼装。</li>
 *   <li><b>{@code status}</b>：标记块是否有效。切换文档版本时，
 *       旧版本块置为 0（失效）而非删除 —— 保留回滚能力。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("t_ai_document_chunk")
@Schema(description = "文档分块")
public class AiDocumentChunk extends BaseEntity {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 所属文档 ID。
     */
    @Schema(description = "所属文档ID")
    private Long docId;

    /**
     * 所属文档版本号。
     * <p>⚠️ 检索时必须按生效版本过滤，避免命中旧版本知识。</p>
     */
    @Schema(description = "所属文档版本号", example = "1")
    private Integer docVersion;

    /**
     * 块序号（在同一文档版本内递增）。
     */
    @Schema(description = "块序号", example = "0")
    private Integer chunkIndex;

    /**
     * 分块原文（用于展示引用出处）。
     */
    @Schema(description = "分块原文")
    private String content;

    /**
     * token 数量（用于控制 Prompt 上下文预算）。
     */
    @Schema(description = "token数量", example = "312")
    private Integer tokenCount;

    /**
     * 向量库中的主键（反向映射）。
     * <p>检索流程：向量库返回 vectorId → 用本字段回 MySQL 查原文与元数据。</p>
     */
    @Schema(description = "向量库主键（反向映射）")
    private String vectorId;

    /**
     * 元数据（JSON）：标题路径、页码、章节等。
     */
    @Schema(description = "元数据（JSON）：标题路径、页码等")
    private String metadataJson;

    /**
     * 块状态。1 有效 / 0 失效（旧版本）。
     */
    @Schema(description = "块状态：1有效 0失效", example = "1")
    private Integer status;

    /**
     * 判断该块是否有效。
     *
     * @return true 表示有效
     */
    public boolean isEffective() {
        return status != null && status == 1;
    }
}
