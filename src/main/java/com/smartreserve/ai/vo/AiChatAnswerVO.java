package com.smartreserve.ai.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.io.Serial;
import java.io.Serializable;
import java.util.List;

/**
 * AI 客服回答 VO
 *
 * <p><b>职责</b>：定义 AI 回答的返回结构，含答案正文与<b>引用出处</b>。</p>
 *
 * <p><b>核心设计决策：为什么必须返回 {@code references}（引用出处）</b></p>
 * <table border="1">
 *   <tr><th>理由</th><th>说明</th></tr>
 *   <tr><td><b>降低幻觉危害</b></td>
 *       <td>客服场景下「错误答案比没有答案更糟」——
 *           可能引发投诉甚至法律风险。展示出处让用户可以自行核实，
 *           也倒逼模型只在有依据时作答</td></tr>
 *   <tr><td><b>建立信任</b></td>
 *       <td>用户看到「来源：《体检须知》第 2 节」会显著提升对答案的信任度，
 *           这比任何「AI 已尽力」的提示都有效</td></tr>
 *   <tr><td><b>可运营</b></td>
 *       <td>运营能通过「哪些 chunk 被高频引用」判断知识库质量；
 *           也能通过「哪些问题无引用」发现知识缺口</td></tr>
 *   <tr><td><b>便于调试</b></td>
 *       <td>回答不对时，能立刻判断是「检索错了」还是「模型胡说」</td></tr>
 * </table>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>{@code confidence}（置信度）</b>：来自向量检索的最高相似度分数。
 *       低于阈值时服务端会走兜底话术而非让 LLM 自由发挥。
 *       把它返回给前端，可用于「低置信度时高亮提示」。</li>
 *   <li><b>{@code needsHuman}（是否需要转人工）</b>：
 *       由服务端判断（无召回 / 置信度低 / 用户点踩），
 *       前端据此展示「转人工」按钮。<b>逻辑放服务端，避免前后端不一致。</b></li>
 *   <li><b>{@code latencyMs}</b>：端到端耗时。AI 链路的性能瓶颈通常在
 *       「Embedding + 向量检索 + LLM 生成」三段，
 *       分开埋点才能定位优化点。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@Schema(description = "AI客服回答")
public class AiChatAnswerVO implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 会话 ID。
     */
    @Schema(description = "会话ID")
    private Long chatSessionId;

    /**
     * 消息 ID（用于点赞/点踩反馈）。
     */
    @Schema(description = "消息ID")
    private Long messageId;

    /**
     * AI 回答正文。
     */
    @Schema(description = "回答正文", example = "体检当天请携带身份证与医保卡，并提前 30 分钟到达。")
    private String answer;

    /**
     * 引用出处列表。
     * <p>⚠️ 空列表表示「知识库无匹配」，此时 {@code answer} 是兜底话术。</p>
     */
    @Schema(description = "引用出处列表")
    private List<Reference> references;

    /**
     * 检索置信度（最高相似度分数，0~1）。
     */
    @Schema(description = "检索置信度（0~1）", example = "0.87")
    private Double confidence;

    /**
     * 是否需要转人工。
     */
    @Schema(description = "是否需要转人工")
    private Boolean needsHuman;

    /**
     * 端到端耗时（毫秒）。
     */
    @Schema(description = "端到端耗时（毫秒）", example = "1240")
    private Long latencyMs;

    /**
     * 引用出处项。
     */
    @Data
    @Schema(description = "引用出处")
    public static class Reference implements Serializable {

        @Serial
        private static final long serialVersionUID = 1L;

        /**
         * 文档 ID。
         */
        @Schema(description = "文档ID")
        private Long docId;

        /**
         * 文档标题。
         */
        @Schema(description = "文档标题", example = "体检预约须知")
        private String docTitle;

        /**
         * 知识块 ID（便于前端跳转或反馈）。
         */
        @Schema(description = "知识块ID")
        private Long chunkId;

        /**
         * 章节路径（来自 chunk 的 metadata）。
         */
        @Schema(description = "章节路径", example = "第二章 > 到场要求")
        private String sectionPath;

        /**
         * 命中片段（截断展示，用于前端做「展开原文」）。
         */
        @Schema(description = "命中片段")
        private String snippet;
    }
}
