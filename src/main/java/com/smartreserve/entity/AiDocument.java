package com.smartreserve.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.io.Serial;

/**
 * AI 知识文档实体（对应表 t_ai_document）  记录上传到知识库的文档及其处理状态
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("t_ai_document")
@Schema(description = "AI知识文档")
public class AiDocument extends BaseEntity {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 文档标题。
     */
    @Schema(description = "文档标题", example = "体检预约须知")
    private String title;

    /**
     * 原始文件名。
     */
    @Schema(description = "原始文件名", example = "体检须知.pdf")
    private String fileName;

    /**
     * 文件访问地址。
     */
    @Schema(description = "文件访问地址")
    private String fileUrl;

    /**
     * 文件类型。pdf / md / txt / docx。
     */
    @Schema(description = "文件类型", example = "pdf")
    private String fileType;

    /**
     * 文档版本号（重建向量时递增）。
     * <p>用于实现「新版本先写完再原子切换」与「一键回滚」。</p>
     */
    @Schema(description = "文档版本号", example = "1")
    private Integer docVersion;

    /**
     * 当前生效版本号。
     * <p>⚠️ 与 {@code docVersion} 的区别：{@code docVersion} 是最新构建的版本，
     * {@code currentVersion} 是当前对外提供检索的版本。
     * 二者不一致说明「新版本已构建但尚未切换」。</p>
     */
    @Schema(description = "当前生效版本号", example = "1")
    private Integer currentVersion;

    /**
     * 切分块数。
     */
    @Schema(description = "切分块数", example = "42")
    private Integer chunkCount;

    /**
     * 处理状态。
     * <p>0 待处理 / 10 解析中 / 20 向量化中 / 30 已生效 / 40 失败 / 50 已下线。</p>
     */
    @Schema(description = "处理状态：0待处理 10解析中 20向量化中 30已生效 40失败 50已下线", example = "30")
    private Integer status;

    /**
     * 失败原因（供运营排查）。
     */
    @Schema(description = "失败原因")
    private String errorMsg;

    /**
     * 上传人（运营账号 ID）。
     */
    @Schema(description = "上传人ID")
    private Long uploadBy;

    /**
     * 判断文档是否可用于检索。
     *
     * @return true 表示已生效
     */
    public boolean isEffective() {
        return status != null && status == 30;
    }

    /**
     * 判断是否存在「已构建但未切换」的新版本。
     *
     * @return true 表示有待切换的新版本
     */
    public boolean hasPendingVersion() {
        return docVersion != null && currentVersion != null && docVersion > currentVersion;
    }
}
