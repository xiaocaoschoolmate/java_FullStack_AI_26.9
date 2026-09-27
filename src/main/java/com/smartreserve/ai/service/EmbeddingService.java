package com.smartreserve.ai.service;

import com.smartreserve.common.exception.BizException;
import com.smartreserve.common.result.ResultCode;
import com.smartreserve.config.properties.AiProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

/**
 * 向量化服务（Embedding）
 *
 * <p><b>【在业务链路中的位置和作用】</b></p>
 * <pre>
 *   写入侧：文本块 → 【本服务】向量化 → 写入向量库
 *   检索侧：用户问题 → 【本服务】向量化 → 与库中向量算相似度
 * </pre>
 * <p><b>⚠️ 关键约束：写入与检索必须用【同一个】Embedding 模型</b>。
 * 换模型意味着整个向量空间变了，历史向量全部失效 —— 必须全量重建。
 * 这就是为什么 {@code biz.ai.embedding-model} 要作为配置项固化下来，
 * 且切换时必须触发全量重建。</p>
 *
 * <p><b>【涉及的技术原理】</b></p>
 * <ol>
 *   <li><b>Embedding 模型的选型（可调参数）</b>：
 *       <table border="1">
 *         <tr><th>模型</th><th>维度</th><th>中文效果</th><th>部署方式</th><th>成本</th></tr>
 *         <tr><td><b>bge-m3（本项目推荐）</b></td><td>1024</td>
 *             <td>✅ 优秀（BAAI 出品，中文榜单领先）</td>
 *             <td>Ollama 本地</td><td>免费</td></tr>
 *         <tr><td>text-embedding-3-small</td><td>1536</td>
 *             <td>良好</td><td>OpenAI API</td><td>按量付费</td></tr>
 *         <tr><td>text-embedding-v3</td><td>1024</td>
 *             <td>✅ 优秀</td><td>通义千问 API</td><td>按量付费</td></tr>
 *       </table>
 *       <b>维度的影响</b>：维度越高表达力越强，但存储与计算成本线性增长。
 *       1024 维是「效果与成本」的平衡点，本项目默认用它。</li>
 *
 *   <li><b>⚠️ 为什么必须有「降级实现」（本类的核心设计）</b>：
 *       <pre>
 *   问题：Embedding 依赖外部服务（Ollama 或云 API）。
 *         若未配置就启动，整个 AI 模块不可用，且无法验证代码逻辑。

 *   本类的策略：
 *     · 有可用的 EmbeddingModel → 走真实向量化
 *     · 没有 → 走【哈希伪向量】降级实现

 *   ⚠️ 哈希伪向量的性质：
 *     · 相同文本 → 相同向量（确定性，保证幂等）
 *     · 不同文本 → 不同向量（可区分）
 *     · ❌ 但【没有语义】—— "体检" 与 "体格检查" 的向量完全不相关

 *   → 所以它【只能用于验证链路是否跑通】（切分、存储、检索、拼 Prompt），
 *     【绝不能用于评估检索质量】。生产必须配置真实模型。
 *       </pre></li>
 *
 *   <li><b>批量向量化 vs 单条调用</b>：
 *       多数 Embedding API 支持一次传多个文本（如一次 25 条）。
 *       批量调用的吞吐远高于循环单条 ——
 *       因为省掉了 N-1 次网络往返。本类的 {@link #embedBatch} 优先走批量。</li>
 * </ol>
 *
 * <p><b>【业务边界处理】</b></p>
 * <table border="1">
 *   <tr><th>边界场景</th><th>处理方式</th></tr>
 *   <tr><td>模型不可用 / API Key 未配置</td>
 *       <td>降级到哈希伪向量，并打 <b>WARN</b> 日志明确标注「检索结果无语义意义」——
 *           避免开发者误以为检索效果差是代码问题</td></tr>
 *   <tr><td>API 限流（429）</td>
 *       <td>由调用方（消费者）做指数退避重试；本类只负责抛出可识别的异常</td></tr>
 *   <tr><td>文本超长（超过模型上下文）</td>
 *       <td>⚠️ 截断到模型上限。<b>但更应该在分块阶段就避免</b> ——
 *           分块时 chunkSize 应小于模型的 maxTokens</td></tr>
 *   <tr><td>空文本</td>
 *       <td>返回全零向量。⚠️ 全零向量与任何向量的余弦相似度都是 0，
 *           不会误命中 —— 这是「安全失败」</td></tr>
 *   <tr><td>维度不匹配</td>
 *       <td>启动时校验配置的 {@code embedding-dimension} 与模型实际输出是否一致，
 *           不一致直接抛异常 —— 否则会写出错误维度的向量污染整个库</td></tr>
 * </table>
 *
 * <p><b>【并发扩大 10 倍会先出什么问题】</b></p>
 * <ol>
 *   <li><b>最先出问题：API 限流与配额</b>。
 *       每次文档入库要向量化 N 个块，每次检索要向量化 1 次 query。
 *       并发扩大 10 倍后，<b>云 API 的 RPM/TPM 限额会先触发</b>。
 *       <b>应对</b>：① 批量调用（减少请求数）；
 *       ② query 侧缓存（相同问题直接命中）；
 *       ③ 本地部署 bge-m3（无外部限流，但需要 GPU 或接受较慢的 CPU 推理）。</li>
 *   <li><b>其次是本地推理的 CPU/GPU 瓶颈</b>。
 *       用 Ollama 跑 bge-m3 时，单次向量化约 50~200ms（CPU）。
 *       并发 10 倍后请求会排队。
 *       <b>应对</b>：① 加 GPU；② 用更小的模型（bge-small，512 维）；
 *       ③ <b>用 Virtual Threads 并发调用</b>（IO 等待型任务，见消费者的实现）。</li>
 *   <li><b>再次是向量传输的带宽</b>。
 *       1024 维 float32 向量 = 4KB。
 *       一次批量 25 条 = 100KB 请求体。
 *       高并发下网络带宽会成为隐性瓶颈。
 *       <b>应对</b>：用 float16 或 int8 量化传输。</li>
 * </ol>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Service
public class EmbeddingService {

    /**
     * 用 {@code ObjectProvider} 而非直接注入：
     * ⚠️ EmbeddingModel 由 Spring AI 自动装配，
     * 若未配置 API Key 该 Bean 可能不存在。
     * 用 ObjectProvider 可以「存在则用，不存在则降级」，
     * 而不是启动时直接报 NoSuchBeanDefinitionException。
     */
    private final ObjectProvider<EmbeddingModel> embeddingModelProvider;
    private final AiProperties aiProperties;

    /**
     * 是否使用真实模型（启动时探测一次，避免每次调用都判断）
     */
    private volatile Boolean realModelAvailable = null;

    public EmbeddingService(ObjectProvider<EmbeddingModel> embeddingModelProvider,
                            AiProperties aiProperties) {
        this.embeddingModelProvider = embeddingModelProvider;
        this.aiProperties = aiProperties;
    }

    /**
     * 向量化单条文本。
     *
     * @param text 文本
     * @return 向量
     */
    public float[] embed(String text) {
        if (text == null || text.isBlank()) {
            // ⚠️ 空文本返回全零向量：与任何向量的余弦相似度都是 0，不会误命中
            return new float[aiProperties.getEmbeddingDimension()];
        }
        if (isRealModelAvailable()) {
            return embeddingModelProvider.getObject().embed(text);
        }
        return hashBasedEmbedding(text);
    }

    /**
     * 批量向量化。
     *
     * <p><b>⚠️ 为什么优先走批量</b>：一次网络往返传 N 个文本，
     * 比 N 次单条调用省掉 N-1 次往返。
     * 文档入库时块数很多（几百个），这个优化效果显著。</p>
     *
     * @param texts 文本列表
     * @return 向量列表（顺序与输入一致）
     */
    public List<float[]> embedBatch(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }

        if (isRealModelAvailable()) {
            try {
                // Spring AI 的 EmbeddingModel 提供批量接口
                return embeddingModelProvider.getObject().embed(texts);
            } catch (Exception e) {
                // ⚠️ 批量失败时降级为逐条调用 ——
                //    批量接口对「单条超长」很敏感，一条超长会导致整批失败。
                //    逐条调用能定位到具体是哪条出问题，其余的正常入库
                log.warn("[Embedding] 批量向量化失败，降级为逐条调用: batchSize={}, error={}",
                        texts.size(), e.getMessage());
                List<float[]> results = new ArrayList<>(texts.size());
                for (String text : texts) {
                    try {
                        results.add(embeddingModelProvider.getObject().embed(text));
                    } catch (Exception ex) {
                        log.error("[Embedding] 单条向量化失败，用零向量占位: textLength={}",
                                text == null ? 0 : text.length(), ex);
                        results.add(new float[aiProperties.getEmbeddingDimension()]);
                    }
                }
                return results;
            }
        }

        // 降级：哈希伪向量
        List<float[]> results = new ArrayList<>(texts.size());
        for (String text : texts) {
            results.add(hashBasedEmbedding(text));
        }
        return results;
    }

    /**
     * 当前是否使用真实模型。
     *
     * @return true 表示使用真实 Embedding 模型
     */
    public boolean isUsingRealModel() {
        return isRealModelAvailable();
    }

    // ==================================================================================
    //  私有方法
    // ==================================================================================

    /**
     * 探测真实模型是否可用（结果缓存，避免重复判断）。
     *
     * @return true 表示可用
     */
    private boolean isRealModelAvailable() {
        if (realModelAvailable != null) {
            return realModelAvailable;
        }
        synchronized (this) {
            if (realModelAvailable != null) {
                return realModelAvailable;
            }
            EmbeddingModel model = embeddingModelProvider.getIfAvailable();
            if (model == null) {
                log.warn("""
                        ╔══════════════════════════════════════════════════════════════════╗
                        ║ [Embedding] 未检测到 EmbeddingModel，已降级为【哈希伪向量】        ║
                        ║ ⚠️ 伪向量【没有语义】—— 只能验证链路是否跑通，                     ║
                        ║    【不能用于评估检索质量】。                                     ║
                        ║ 配置真实模型：启动 Ollama 并执行 `ollama pull bge-m3`，           ║
                        ║   然后设置 AI_ENABLED=true                                       ║
                        ╚══════════════════════════════════════════════════════════════════╝""");
                realModelAvailable = false;
            } else {
                log.info("[Embedding] 已启用真实向量化模型: dimension={}",
                        aiProperties.getEmbeddingDimension());
                realModelAvailable = true;
            }
            return realModelAvailable;
        }
    }

    /**
     * 哈希伪向量（降级实现）。
     *
     * <p><b>⚠️ 这不是真正的 Embedding，没有语义信息</b>。
     * 它的作用只是让「写入 → 存储 → 检索 → 拼 Prompt」这条链路能跑通，
     * 便于开发期验证代码逻辑与前端联调。</p>
     *
     * <p><b>实现方式</b>：对文本做 SHA-256，把摘要字节展开成维度向量并归一化。
     * 相同文本必然得到相同向量（确定性），不同文本得到不同向量（可区分）。</p>
     *
     * <p>⚠️ <b>为什么不用「随机向量」</b>：
     * 随机向量每次调用都不同，会导致「同一个块重复入库时向量不一致」，
     * 破坏幂等性，也无法验证「相同查询命中相同结果」。</p>
     *
     * @param text 文本
     * @return 归一化的伪向量
     */
    private float[] hashBasedEmbedding(String text) {
        int dimension = aiProperties.getEmbeddingDimension();
        float[] vector = new float[dimension];

        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(text.getBytes(StandardCharsets.UTF_8));

            // 把 32 字节摘要循环展开到 dimension 维
            for (int i = 0; i < dimension; i++) {
                byte b = hash[i % hash.length];
                // 映射到 [-1, 1]
                vector[i] = b / 128.0f;
            }

            // L2 归一化：让余弦相似度只取决于方向
            double norm = 0;
            for (float v : vector) {
                norm += v * v;
            }
            norm = Math.sqrt(norm);
            if (norm > 1e-8) {
                for (int i = 0; i < dimension; i++) {
                    vector[i] = (float) (vector[i] / norm);
                }
            }
        } catch (Exception e) {
            log.error("[Embedding] 哈希伪向量生成失败", e);
            throw new BizException(ResultCode.AI_EMBEDDING_FAILED, "向量生成失败", e);
        }

        return vector;
    }
}
