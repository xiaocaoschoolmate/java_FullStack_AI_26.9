package com.smartreserve.config.properties;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.validation.annotation.Validated;

/**
 * AI 客服模块配置属性
 *
 * <p><b>职责</b>：绑定 {@code application.yml} 中 {@code biz.ai.*} 的配置项，
 * 把「模型选择、检索参数、分块策略」等与业务解耦。</p>
 *
 * <p><b>一、为什么要有 {@code enabled} 总开关（重要的工程实践）</b></p>
 * <ul>
 *   <li>AI 模块依赖外部服务（LLM API 或本地 Ollama）。
 *       若未配置 API Key 就启动应用，会导致<b>启动失败</b>或<b>每次调用报错</b>。</li>
 *   <li>加总开关后，默认 {@code false}，应用可以正常启动并跑通预约主链路；
 *       配置好模型后再打开。这让「项目能跑起来」这件事不再依赖外部服务。</li>
 *   <li>面试时这也是个加分点：<b>「可降级设计」</b>——核心链路不能被非核心依赖拖垮。</li>
 * </ul>
 *
 * <p><b>二、关键检索参数的设计理由</b></p>
 * <table border="1">
 *   <tr><th>参数</th><th>取值</th><th>为什么这么定</th></tr>
 *   <tr><td>retrieve-top-k</td><td>8</td>
 *       <td>召回阶段「宁可多召回，不可漏召回」。召回 8 条后由 Rerank 精排到 3 条，
 *           比直接召回 3 条效果更好（Rerank 能纠正向量召回的排序偏差）</td></tr>
 *   <tr><td>rerank-top-n</td><td>3</td>
 *       <td>送入 Prompt 的上下文条数。⚠️ 不是越多越好：
 *           ① 上下文越长，LLM 越容易被无关内容干扰（「迷失在中间」现象）；
 *           ② token 成本线性增长；③ 首字延迟变高</td></tr>
 *   <tr><td>score-threshold</td><td>0.6</td>
 *       <td><b>防幻觉的关键闸门</b>。低于阈值直接判定「知识库无答案」并转人工，
 *           绝不让 LLM 自由发挥。客服场景下「错误答案比没有答案更糟」——
 *           可能引发投诉甚至法律风险</td></tr>
 *   <tr><td>chunk-overlap</td><td>128</td>
 *       <td>分块重叠。若不重叠，答案可能正好被切在边界上，
 *           导致「两个块各含一半答案，检索时都只匹配到一半」→ 回答残缺</td></tr>
 * </table>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>向量维度必须与模型匹配</b>：{@code bge-m3} 输出 1024 维，
 *       {@code text-embedding-3-small} 输出 1536 维。
 *       维度配错会在向量库写入时直接报错。</li>
 *   <li><b>RAG 的「两阶段检索」</b>：召回（Recall，追求高召回率）→
 *       精排（Rerank，追求高准确率）。这是工业界 RAG 的标准架构，
 *       比「单阶段向量检索」效果显著更好。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@Validated
@Component
@ConfigurationProperties(prefix = "biz.ai")
public class AiProperties {

    /**
     * AI 模块总开关。
     * <p>默认关闭，保证「未配置模型时应用仍能正常启动」。</p>
     */
    private Boolean enabled = false;

    /**
     * 对话模型提供方：{@code ollama}（本地免费）/ {@code openai} / {@code dashscope} / {@code deepseek}。
     */
    private String chatProvider = "ollama";

    /**
     * 对话模型名称。
     */
    private String chatModel = "qwen2.5:7b";

    /**
     * 向量模型提供方。
     */
    private String embeddingProvider = "ollama";

    /**
     * 向量模型名称。
     */
    private String embeddingModel = "bge-m3";

    /**
     * 向量库类型：{@code redis}（Redis Stack/RediSearch，本项目默认）/ {@code pgvector} / {@code milvus}。
     * <p><b>为什么默认 Redis</b>：项目已经用了 Redis，用 Redis Stack 做向量检索
     * 可以省掉单独部署 Milvus/PgVector 的成本，一个容器搞定缓存 + 向量库。</p>
     */
    private String vectorStore = "redis";

    /**
     * 向量维度。
     * <p>⚠️ 必须与 {@link #embeddingModel} 的输出维度严格一致，
     * 否则写入向量库时报错。</p>
     */
    @Min(value = 64, message = "向量维度不能小于 64")
    @Max(value = 4096, message = "向量维度不能超过 4096")
    private int embeddingDimension = 1024;

    /**
     * 向量检索召回数量。
     */
    @Min(value = 1, message = "召回数量不能小于 1")
    @Max(value = 50, message = "召回数量不能超过 50")
    private int retrieveTopK = 8;

    /**
     * 重排后送入 Prompt 的文档块数量。
     */
    @Min(value = 1, message = "精排数量不能小于 1")
    @Max(value = 10, message = "精排数量不能超过 10")
    private int rerankTopN = 3;

    /**
     * 相似度阈值。
     * <p>低于该值判定「知识库无答案」，走兜底话术并引导转人工。</p>
     * <p><b>为什么这是防幻觉最重要的参数</b>：LLM 在「没有上下文」时
     * 仍会编造看似合理的答案。阈值闸门是阻止它自由发挥的唯一手段。</p>
     */
    private Double scoreThreshold = 0.6;

    /**
     * 单次回答允许消耗的最大 token 数。
     */
    @Min(value = 128, message = "最大 token 数不能小于 128")
    private int maxTokens = 1024;

    /**
     * 文档分块大小（token 数）。
     */
    @Min(value = 128, message = "分块大小不能小于 128")
    @Max(value = 2048, message = "分块大小不能超过 2048")
    private int chunkSize = 512;

    /**
     * 文档分块重叠大小（token 数）。
     */
    @Min(value = 0, message = "重叠大小不能为负数")
    private int chunkOverlap = 128;

    /**
     * 单个文档最大字节数。
     */
    @Min(value = 1024, message = "文档大小上限不能小于 1KB")
    private long maxDocumentSize = 52_428_800L;

    // ==================================================================================
    //  文件存储配置
    // ==================================================================================

    /**
     * 文件存储类型：{@code local}（本地磁盘，开发默认）/ {@code minio}（对象存储）。
     *
     * <p>⚠️ <b>为什么要做成可切换</b>：
     * 本地无 MinIO 时项目仍能跑通全链路（上传 → 解析 → 向量化 → 检索），
     * 否则开发者会被迫先搭一套对象存储才能验证 AI 功能。</p>
     */
    private String storageType = "local";

    /**
     * 本地存储路径（{@code storage-type=local} 时生效）。
     */
    private String localStoragePath = "./data/ai-docs";

    /**
     * MinIO 配置（{@code storage-type=minio} 时生效）。
     */
    private Minio minio = new Minio();

    /**
     * 单文档抽取的字符数上限（防止大 PDF 撑爆内存）。
     */
    @Min(value = 1000, message = "文本长度上限不能小于 1000")
    private int maxTextLength = 500_000;

    /**
     * MinIO 配置。
     */
    @Data
    public static class Minio {
        /**
         * 服务地址，如 {@code http://localhost:9000}
         */
        private String endpoint = "http://localhost:9000";

        /**
         * 访问密钥
         */
        private String accessKey = "";

        /**
         * 密钥
         */
        private String secretKey = "";

        /**
         * 桶名
         */
        private String bucket = "smart-reserve";

        /**
         * 预签名 URL 有效期（秒）。
         * <p>⚠️ 不宜过长：链接一旦泄露，在有效期内任何人都能访问。</p>
         */
        private int presignedExpirySeconds = 3600;
    }

    /**
     * 判断 AI 功能是否可用。
     *
     * @return true 表示可用
     */
    public boolean isAvailable() {
        return Boolean.TRUE.equals(enabled);
    }

    /**
     * 校验分块参数是否合法。
     *
     * <p><b>为什么需要这个方法</b>：{@code chunkOverlap} 必须小于 {@code chunkSize}，
     * 否则分块会陷入死循环（每次只前进负数个字符）。
     * JSR-380 注解无法表达「字段之间的相对约束」，需要手写校验。</p>
     *
     * @return true 表示参数合法
     */
    public boolean isChunkConfigValid() {
        return chunkOverlap >= 0 && chunkOverlap < chunkSize;
    }
}
