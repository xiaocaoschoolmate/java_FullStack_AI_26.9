package com.smartreserve.ai.service;

import java.util.List;

/**
 * 向量库服务
 *
 * <p><b>【在业务链路中的位置和作用】</b></p>
 * <pre>
 *   写入侧：TextChunkService 切出的块 → 【本服务】向量化 + 入库
 *   检索侧：用户问题 → 【本服务】向量化 + Top-K 相似度检索 → 命中的块
 * </pre>
 *
 * <p><b>【涉及的技术原理】</b></p>
 * <ol>
 *   <li><b>Embedding 是什么（一句话）</b>：
 *       把文本映射成高维空间中的一个点，<b>语义相近的文本距离更近</b>。
 *       于是「找相关内容」变成了「找最近的点」—— 数学问题，可高效求解。</li>
 *
 *   <li><b>⚠️ 相似度度量方式的选择（可调参数）</b>：
 *       <table border="1">
 *         <tr><th>度量</th><th>公式</th><th>适用场景</th></tr>
 *         <tr><td>余弦相似度</td><td>{@code cos(θ) = A·B / (|A||B|)}</td>
 *             <td>✅ <b>文本检索的标准选择</b>：
 *                 只关心方向（语义），不关心长度（文本长短）</td></tr>
 *         <tr><td>欧氏距离</td><td>{@code √Σ(ai-bi)²}</td>
 *             <td>受向量长度影响大，文本场景不推荐</td></tr>
 *         <tr><td>内积</td><td>{@code A·B}</td>
 *             <td>当向量已归一化时等价于余弦相似度，计算更快</td></tr>
 *       </table>
 *       <b>本项目统一用余弦相似度</b>，取值范围 [-1, 1]，
 *       文本场景下通常落在 [0, 1]，可直接当作「置信度」使用。</li>
 *
 *   <li><b>⚠️ Top-K 怎么选（可调参数）</b>：
 *       <pre>
 *   K 太小（如 2）→ 可能漏掉真正相关的块（召回率低）
 *   K 太大（如 50）→ 噪音块混入，且送入 Rerank/Prompt 的量暴增

 *   本项目采用【两阶段检索】：
 *     ① 召回阶段 K=8   —— 宁可多召回，不可漏召回
 *     ② 精排阶段 N=3   —— 用 Rerank 模型重新排序，只取前 3 送入 Prompt

 *   ⚠️ 为什么分两阶段而不是直接用 K=3：
 *     向量检索的排序【经常不准】—— Top1 未必最相关。
 *     Rerank 模型（Cross-Encoder）能同时看「问题 + 候选块」，
 *     精度显著高于向量检索（Bi-Encoder），但计算慢，所以只对少量候选做。
 *     这是工业界 RAG 的标准架构。
 *       </pre></li>
 *
 *   <li><b>HNSW 索引原理（向量库为什么快）</b>：
 *       <pre>
 *   暴力检索：计算 query 与所有 N 个向量的相似度 → O(N)
 *            10 万块 × 1024 维 ≈ 1 亿次浮点运算，约数百毫秒

 *   HNSW（Hierarchical Navigable Small World）：
 *     构建「多层跳表式」的近邻图
 *       顶层稀疏（长距离跳跃，快速接近目标区域）
 *       底层密集（精确定位）
 *     检索时从顶层开始贪心搜索，逐层下沉 → O(logN)
 *     → 同样 10 万块，耗时降到毫秒级

 *   ⚠️ 代价：HNSW 是【近似】最近邻（ANN），
 *      可能漏掉真正的最近邻（召回率约 95%~99%，取决于 ef_search 参数）。
 *      对 RAG 场景完全够用 —— 检索少 1 个块远不如「快 100 倍」重要。
 *       </pre></li>
 * </ol>
 *
 * <p><b>【业务边界处理】</b></p>
 * <table border="1">
 *   <tr><th>边界场景</th><th>处理方式</th></tr>
 *   <tr><td>向量库不可用</td>
 *       <td>检索侧：返回空列表 → 上层走兜底话术（<b>fail-safe</b>，
 *           绝不能因为向量库挂了就给用户编造答案）<br>
 *           写入侧：抛异常 → 消息重试 → 最终进死信队列</td></tr>
 *   <tr><td>Embedding 服务限流</td>
 *       <td>指数退避重试；批量调用时失败的部分单独重试</td></tr>
 *   <tr><td>文档重建向量（版本切换）</td>
 *       <td>⚠️ 新版本块<b>先写完后原子切换</b>，
 *           切换前检索仍走旧版本，用户完全无感（详见 AiDocument.docVersion）</td></tr>
 *   <tr><td>检索结果为空</td>
 *       <td>返回空列表，由上层判定「知识库无匹配」并走兜底 ——
 *           <b>空结果不是异常，是正常业务分支</b></td></tr>
 *   <tr><td>维度不匹配</td>
 *       <td>写入前校验向量维度与配置一致，不一致直接报错 ——
 *           否则向量库里会混入不同维度的向量，检索时报难以理解的错误</td></tr>
 * </table>
 *
 * <p><b>【并发扩大 10 倍会先出什么问题】</b></p>
 * <ol>
 *   <li><b>最先出问题：Embedding API 的调用量</b>。
 *       每次检索要把 query 向量化（1 次调用），
 *       每次文档入库要把 N 个块向量化（N 次调用）。
 *       并发扩大 10 倍后，<b>API 限流会先触发</b>。
 *       <b>应对</b>：① 批量调用（一次传多个文本）；
 *       ② query 侧加缓存（相同问题不重复向量化，见 AiChatService 的 Redis 缓存）；
 *       ③ 自建 Embedding 服务（Ollama + bge-m3），无外部限流。</li>
 *   <li><b>其次是向量库的内存</b>。
 *       HNSW 索引需要把向量常驻内存：100 万块 × 1024 维 × 4 字节 ≈ 4GB。
 *       数据量扩大 10 倍后，内存会成为硬约束。
 *       <b>应对</b>：① 降低维度（用 512 维的模型）；
 *       ② 向量量化（PQ/SQ，用精度换内存）；
 *       ③ 分片（按文档类别拆到多个索引）。</li>
 *   <li><b>再次是检索延迟的长尾</b>。
 *       HNSW 的 ef_search 参数越大召回越准但越慢。
 *       高并发下长尾延迟会明显。
 *       <b>应对</b>：① 调低 ef_search 换取延迟；
 *       ② 加 query 结果缓存（热门问题直接命中缓存，不走向量库）。</li>
 * </ol>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
public interface VectorStoreService {

    /**
     * 批量写入文档块（含向量化）。
     *
     * <p>⚠️ 调用方需保证「同一文档版本」的块一次性写完，
     * 再由外部做版本切换 —— 避免用户检索到「半新半旧」的知识。</p>
     *
     * @param docId       文档 ID
     * @param docVersion  文档版本号
     * @param docTitle    文档标题
     * @param chunks      分块列表
     * @return 成功写入的块数
     */
    int addChunks(Long docId, Integer docVersion, String docTitle,
                  List<TextChunkService.Chunk> chunks);

    /**
     * 相似度检索。
     *
     * @param query 查询文本（内部会做向量化）
     * @param topK  召回数量
     * @return 检索结果（按相似度降序）
     */
    List<SearchResult> similaritySearch(String query, int topK);

    /**
     * 按文档 ID 删除所有向量（文档下线时使用）。
     *
     * @param docId 文档 ID
     * @return 删除的数量
     */
    int deleteByDocId(Long docId);

    /**
     * 当前实现类型（用于日志与运维排查）。
     *
     * @return 类型名，如 {@code redis} / {@code pgvector}
     */
    String getType();

    /**
     * 检索结果。
     *
     * @param chunkId     知识块 ID
     * @param docId       文档 ID
     * @param docTitle    文档标题
     * @param sectionPath 章节路径（用于引用展示）
     * @param content     块内容
     * @param score       相似度分数（0~1，越高越相关）
     */
    record SearchResult(Long chunkId, Long docId, String docTitle,
                        String sectionPath, String content, double score) {
    }
}
