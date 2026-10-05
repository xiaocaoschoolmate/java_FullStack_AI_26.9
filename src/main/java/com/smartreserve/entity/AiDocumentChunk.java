package com.smartreserve.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.io.Serial;

/**
 * 文档分块实体（对应表 t_ai_document_chunk）  存储文档切分后的每一个知识块，是 RAG 检索的<b>最小单位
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
