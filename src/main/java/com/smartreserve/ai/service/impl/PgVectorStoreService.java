package com.smartreserve.ai.service.impl;

import com.smartreserve.ai.service.EmbeddingService;
import com.smartreserve.ai.service.TextChunkService;
import com.smartreserve.ai.service.VectorStoreService;
import com.smartreserve.config.properties.AiProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.pgvector.PgVectorStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * PgVector 向量库实现（生产方案）
 *
 * <p><b>【在业务链路中的位置和作用】</b>：
 * 配置 {@code biz.ai.vector-store=pgvector} 时启用，替代 Redis 暴力检索实现。</p>
 *
 * <p><b>【涉及的技术原理】</b></p>
 * <ol>
 *   <li><b>⚠️ HNSW vs IVFFlat（PgVector 的两种索引）</b>
 *       <table border="1">
 *         <tr><th>索引</th><th>构建速度</th><th>查询速度</th><th>召回率</th><th>适用</th></tr>
 *         <tr><td><b>HNSW（本项目）</b></td><td>慢</td><td>✅ 快</td><td>✅ 高</td>
 *             <td>在线检索（数据量中等、要求低延迟）</td></tr>
 *         <tr><td>IVFFlat</td><td>✅ 快</td><td>中等</td><td>中等（需先有数据再建索引）</td>
 *             <td>超大数据量、可接受略低召回率</td></tr>
 *       </table>
 *       <b>HNSW 的原理</b>：构建多层近邻图，顶层稀疏（长跳）、底层密集（精定位），
 *       检索从顶层贪心下沉 → O(logN)。
 *       <b>IVFFlat 的原理</b>：用 K-means 把向量聚成 N 个簇，
 *       检索时只查最近的几个簇 → 牺牲召回率换速度。
 *       ⚠️ IVFFlat 必须在<b>有数据之后</b>再建索引，否则聚类中心不准。</li>
 *
 *   <li><b>⚠️ 距离度量必须与 Embedding 模型匹配</b>：
 *       <pre>
 *   PgVector 支持三种距离：
 *     · COSINE_DISTANCE    余弦距离 = 1 - 余弦相似度   ← 文本检索标准
 *     · EUCLIDEAN_DISTANCE 欧氏距离
 *     · NEGATIVE_INNER_PRODUCT 负内积

 *   ⚠️ 索引的 opclass 必须与距离度量对应，否则索引不被使用（退化为全表扫描）：
 *     vector_cosine_ops   ← COSINE
 *     vector_l2_ops       ← EUCLIDEAN
 *     vector_ip_ops       ← INNER PRODUCT
 *   Spring AI 的 PgVectorStore 会自动处理这个对应关系
 *       </pre></li>
 *
 *   <li><b>⚠️ 为什么必须有独立的 PostgreSQL 数据源</b>：
 *       本项目主库是 MySQL，而 PgVector 是 PostgreSQL 的扩展。
 *       两者必须用不同的 DataSource（不同驱动、不同连接池）。
 *       Spring Boot 的「多数据源」场景下，需要：
 *         ① 手动构造 DataSource（不能靠自动装配，否则会与 MySQL 冲突）
 *         ② 用 {@code @ConfigurationProperties} 绑定独立的配置前缀
 *         ③ 标注 {@code @Primary} 的那个才是默认数据源（本项目是 MySQL）
 *       </pre></li>
 * </ol>
 *
 * <p><b>【业务边界处理】</b>：与 Redis 实现一致，额外处理：</p>
 * <ul>
 *   <li><b>表不存在</b>：{@code initializeSchema(true)} 自动建表 + 建索引。
 *       ⚠️ 生产环境建议关闭自动建表（权限最小化），由 DBA 预建</li>
 *   <li><b>维度变更</b>：⚠️ 修改 embedding-dimension 后<b>必须重建表和索引</b>，
 *       否则插入会报维度错误。本项目通过 doc_version 全量重建来规避</li>
 * </ul>
 *
 * <p><b>【并发扩大 10 倍会先出什么问题】</b></p>
 * <ol>
 *   <li><b>最先出问题：HNSW 索引的内存</b>。
 *       PgVector 的 HNSW 索引默认常驻 shared_buffers 之外的内存，
 *       100 万 × 1024 维 ≈ 4GB。数据量扩大 10 倍后需要相应扩容内存。
 *       <b>应对</b>：① 降低维度；② 用半精度（halfvec，PG16+）；③ 分表。</li>
 *   <li><b>其次是 PostgreSQL 的连接数</b>。
 *       向量检索是长查询（尤其 ef_search 大时），
 *       连接被长时间占用。并发扩大 10 倍会打满连接池。
 *       <b>应对</b>：① 独立部署 PgVector（不与业务库共享实例）；
 *       ② 用 PgBouncer 做连接池；③ 加 query 缓存减少检索次数。</li>
 *   <li><b>再次是索引构建的阻塞</b>。
 *       重建 HNSW 索引时会持有锁，期间写入会阻塞。
 *       文档量扩大 10 倍后重建时间从秒级涨到分钟级。
 *       <b>应对</b>：用 {@code CREATE INDEX CONCURRENTLY}（不阻塞写），
 *       代价是构建时间更长。</li>
 * </ol>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Service
@ConditionalOnProperty(prefix = "biz.ai", name = "vector-store", havingValue = "pgvector")
public class PgVectorStoreService implements VectorStoreService {

    private final AiProperties aiProperties;
    private final EmbeddingService embeddingService;
    private final ObjectProvider<EmbeddingModel> embeddingModelProvider;
    private final ObjectProvider<DataSource> pgVectorDataSourceProvider;

    /**
     * PgVectorStore 实例（延迟初始化，避免启动时因 PG 未就绪而失败）
     */
    private volatile PgVectorStore vectorStore;

    public PgVectorStoreService(AiProperties aiProperties,
                                EmbeddingService embeddingService,
                                ObjectProvider<EmbeddingModel> embeddingModelProvider,
                                ObjectProvider<DataSource> pgVectorDataSourceProvider) {
        this.aiProperties = aiProperties;
        this.embeddingService = embeddingService;
        this.embeddingModelProvider = embeddingModelProvider;
        this.pgVectorDataSourceProvider = pgVectorDataSourceProvider;
    }

    /**
     * 批量写入文档块。
     *
     * @param docId      文档 ID
     * @param docVersion 版本号
     * @param docTitle   文档标题
     * @param chunks     分块列表
     * @return 成功写入的块数
     */
    @Override
    public int addChunks(Long docId, Integer docVersion, String docTitle,
                         List<TextChunkService.Chunk> chunks) {
        if (chunks == null || chunks.isEmpty()) {
            return 0;
        }

        PgVectorStore store = getOrCreateVectorStore();
        if (store == null) {
            throw new IllegalStateException("PgVectorStore 不可用，请检查 PostgreSQL 与 pgvector 扩展配置");
        }

        // ---------- 构建 Document 列表 ----------
        // ⚠️ metadata 是「引用溯源」的载体：检索出来时能知道
        //    这个块来自哪个文档、哪个章节、哪个版本
        List<Document> documents = new ArrayList<>(chunks.size());
        for (TextChunkService.Chunk chunk : chunks) {
            Map<String, Object> metadata = new HashMap<>(8);
            metadata.put("docId", docId);
            metadata.put("docVersion", docVersion);
            metadata.put("docTitle", docTitle);
            metadata.put("sectionPath", chunk.sectionPath());
            metadata.put("chunkIndex", chunk.index());

            documents.add(new Document(chunk.content(), metadata));
        }

        // ---------- 批量写入（Spring AI 内部会调用 Embedding 模型） ----------
        try {
            store.add(documents);
            log.info("[PgVector] 写入完成: docId={}, version={}, count={}",
                    docId, docVersion, documents.size());
            return documents.size();
        } catch (Exception e) {
            log.error("[PgVector] 写入失败: docId={}", docId, e);
            throw new IllegalStateException("PgVector 写入失败: " + e.getMessage(), e);
        }
    }

    /**
     * 相似度检索。
     *
     * @param query 查询文本
     * @param topK  召回数量
     * @return 检索结果
     */
    @Override
    public List<SearchResult> similaritySearch(String query, int topK) {
        PgVectorStore store = getOrCreateVectorStore();
        if (store == null || query == null || query.isBlank()) {
            return List.of();
        }

        try {
            // Spring AI 的 SearchRequest：封装 query + topK + 相似度阈值
            SearchRequest request = SearchRequest.builder()
                    .query(query)
                    .topK(topK)
                    // ⚠️ similarityThreshold 是「服务端过滤」：
                    //    低于阈值的直接不返回，减少网络传输与后续处理。
                    //    这与应用层的「置信度门控」形成双重防护
                    .similarityThreshold(0.0)
                    .build();

            List<Document> documents = store.similaritySearch(request);
            if (documents == null || documents.isEmpty()) {
                return List.of();
            }

            return documents.stream()
                    .map(this::toSearchResult)
                    .collect(Collectors.toList());

        } catch (Exception e) {
            log.error("[PgVector] 检索失败: query={}", query, e);
            // ⚠️ fail-safe：检索失败返回空列表，让上层走兜底话术，
            //    而不是抛异常让用户看到 500
            return List.of();
        }
    }

    /**
     * 按文档 ID 删除。
     *
     * @param docId 文档 ID
     * @return 删除数量
     */
    @Override
    public int deleteByDocId(Long docId) {
        PgVectorStore store = getOrCreateVectorStore();
        if (store == null) {
            return 0;
        }
        try {
            // ⚠️ Spring AI 的 delete 支持按「表达式」过滤 metadata
            String filterExpression = "docId == " + docId;
            store.delete(filterExpression);
            log.info("[PgVector] 已删除文档向量: docId={}", docId);
            // Spring AI 的 delete 不返回删除数量，返回 0 表示「已执行」
            return 0;
        } catch (Exception e) {
            log.error("[PgVector] 删除失败: docId={}", docId, e);
            return 0;
        }
    }

    /**
     * 实现类型。
     *
     * @return {@code pgvector}
     */
    @Override
    public String getType() {
        return "pgvector";
    }

    // ==================================================================================
    //  私有方法
    // ==================================================================================

    /**
     * 延迟初始化 PgVectorStore（双重检查锁）。
     *
     * <p>⚠️ <b>为什么不直接 {@code @Bean} 声明</b>：
     * 若在启动时构造，PostgreSQL 未就绪会导致应用启动失败。
     * 延迟到首次使用时构造，可以让「只想跑预约链路」的场景不受影响。</p>
     *
     * @return PgVectorStore 实例，不可用时返回 null
     */
    private PgVectorStore getOrCreateVectorStore() {
        if (vectorStore != null) {
            return vectorStore;
        }
        synchronized (this) {
            if (vectorStore != null) {
                return vectorStore;
            }

            EmbeddingModel embeddingModel = embeddingModelProvider.getIfAvailable();
            DataSource dataSource = pgVectorDataSourceProvider.getIfAvailable();

            if (embeddingModel == null || dataSource == null) {
                log.warn("[PgVector] EmbeddingModel 或 DataSource 不可用，PgVector 未初始化。"
                        + "请检查 spring.datasource.pgvector.* 与 AI 模型配置");
                return null;
            }

            try {
                JdbcTemplate jdbcTemplate = new JdbcTemplate(dataSource);
                vectorStore = PgVectorStore.builder(jdbcTemplate, embeddingModel)
                        // ⚠️ 自动建表 + 建索引。生产环境建议关闭，由 DBA 预建
                        .initializeSchema(true)
                        .schemaName("public")
                        .vectorTableName("t_ai_vector_store")
                        .dimensions(aiProperties.getEmbeddingDimension())
                        // ⚠️ 距离度量必须与 Embedding 模型匹配，文本场景用余弦
                        .distanceType(PgVectorStore.PgDistanceType.COSINE_DISTANCE)
                        // ⚠️ HNSW 适合在线检索（快、召回率高）
                        .indexType(PgVectorStore.PgIndexType.HNSW)
                        .build();

                log.info("[PgVector] 初始化成功: dimension={}, indexType=HNSW, distance=COSINE",
                        aiProperties.getEmbeddingDimension());
                return vectorStore;

            } catch (Exception e) {
                log.error("[PgVector] 初始化失败", e);
                return null;
            }
        }
    }

    /**
     * Document → SearchResult。
     *
     * <p>⚠️ Spring AI 1.0 的 {@code Document.getScore()} 返回的是
     * <b>距离</b>（越小越相似），需要转成「相似度」（越大越相似）——
     * 用 {@code 1 - distance}。混淆这两个概念会导致「最不相关的排在最前面」。</p>
     *
     * @param document Spring AI 文档对象
     * @return 检索结果
     */
    private SearchResult toSearchResult(Document document) {
        Map<String, Object> metadata = document.getMetadata();

        Long docId = toLong(metadata.get("docId"));
        Long chunkId = toLong(metadata.get("chunkIndex"));
        String docTitle = String.valueOf(metadata.getOrDefault("docTitle", ""));
        String sectionPath = String.valueOf(metadata.getOrDefault("sectionPath", ""));

        // 距离 → 相似度（余弦距离范围 [0,2]，相似度 = 1 - 距离，范围 [-1,1]）
        Double distance = document.getScore();
        double score = distance == null ? 0.0 : 1.0 - distance;

        return new SearchResult(chunkId, docId, docTitle, sectionPath, document.getText(), score);
    }

    /**
     * 安全地把 Object 转成 Long。
     *
     * @param value 值
     * @return Long，转换失败时返回 null
     */
    private Long toLong(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return Long.valueOf(value.toString());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
