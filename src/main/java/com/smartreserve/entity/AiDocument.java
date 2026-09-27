package com.smartreserve.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.io.Serial;

/**
 * AI 知识文档实体（对应表 t_ai_document）
 *
 * <p><b>职责</b>：记录上传到知识库的文档及其处理状态。</p>
 *
 * <p><b>核心设计决策：为什么需要 {@code docVersion}（文档版本号）</b></p>
 * <p>文档更新时要重建全部向量。若直接覆盖旧 chunk，会出现两个严重问题：</p>
 * <table border="1">
 *   <tr><th>问题</th><th>后果</th><th>版本号如何解决</th></tr>
 *   <tr><td><b>半新半旧</b></td>
 *       <td>重建过程中（可能持续几十秒），用户检索会命中「一部分已更新、
 *           一部分还是旧内容」的知识，答案自相矛盾</td>
 *       <td>新版本 chunk 全部写完后，<b>原子切换</b>生效版本号
 *           （Redis 里存 {@code ai:doc:version:{docId}}），
 *           切换前的查询仍走旧版本，完全不受影响</td></tr>
 *   <tr><td><b>无法回滚</b></td>
 *       <td>新文档有问题时（如上传了错误版本），旧知识已被覆盖，
 *           只能重新上传，期间知识库是空的</td>
 *       <td>旧版本 chunk 保留（{@code status=0}），
 *           把版本号改回去即可<b>一键回滚</b></td></tr>
 * </table>
 * <p><b>这是「蓝绿发布」思想在数据层面的应用</b>：新版本先建好，再切流量。</p>
 *
 * <p><b>为什么处理是异步的（{@code status} 状态机）</b></p>
 * <ul>
 *   <li>一个 50 页 PDF 的解析 + 分块 + 向量化可能耗时 30 秒以上。</li>
 *   <li>若同步处理，运营上传时会看到接口超时（Nginx 默认 60s 超时），
 *       且期间占用 Web 线程。</li>
 *   <li>所以：上传接口只负责<b>存文件 + 落库 + 发 MQ</b>（毫秒级返回），
 *       解析与向量化由 MQ 消费者异步完成。</li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>状态机</b>：0 待处理 → 10 解析中 → 20 向量化中 → 30 已生效；
 *       任一步失败 → 40 失败（记录 {@code errorMsg} 供运营排查）；
 *       文档下线 → 50 已下线。</li>
 *   <li><b>{@code errorMsg} 的价值</b>：AI 处理链路的失败原因很多
 *       （加密 PDF、扫描件无文字层、Embedding 服务限流、超长文档），
 *       把原因返回给运营，运营才能自行解决（如转成文字版重新上传）。</li>
 * </ul>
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
