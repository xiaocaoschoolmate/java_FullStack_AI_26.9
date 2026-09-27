package com.smartreserve.ai.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.smartreserve.ai.service.EmbeddingService;
import com.smartreserve.ai.service.TextChunkService;
import com.smartreserve.ai.service.VectorStoreService;
import com.smartreserve.common.util.RedisUtil;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Redis 向量库实现（暴力检索，开发/小数据量方案）
 *
 * <p><b>【在业务链路中的位置和作用】</b>：
 * 当 {@code biz.ai.vector-store=redis}（默认）时启用。
 * 用 Redis Hash 存向量，检索时<b>暴力计算余弦相似度</b>。</p>
 *
 * <p><b>【涉及的技术原理】</b></p>
 * <ol>
 *   <li><b>⚠️ 本实现的核心局限：O(N) 暴力检索</b>
 *       <pre>
 *   每次检索要：HGETALL 取出所有向量 → 逐个算余弦相似度 → 排序取 TopK

 *   复杂度：O(N × D)，N=块数，D=维度
 *   实测量级（1024 维）：
 *     · 1 千块   → 约 1ms     ✅ 可用
 *     · 1 万块   → 约 10ms    ⚠️ 可接受
 *     · 10 万块  → 约 100ms   ❌ 太慢
 *     · 100 万块 → 约 1s+     ❌ 不可用

 *   → 本实现【只适合开发环境与演示】。
 *     生产必须换 PgVector / Milvus（HNSW 索引，O(logN)）。
 *     切换方式：biz.ai.vector-store=pgvector
 *       </pre></li>
 *
 *   <li><b>为什么用 Redis Hash 而不是 String</b>：
 *       <pre>
 *   Hash 的 field = chunkId，value = 向量+元数据的 JSON
 *   → 优点：① 一个文档的所有块聚在一个 Key 下，删除文档只需 DEL 一个 Key
 *           ② HGETALL 一次网络往返取回全部，比 N 次 GET 快
 *   → 如果每个块一个 String Key，删除文档需要先 KEYS 扫描（阻塞 Redis），
 *     且取回全部向量需要 N 次往返
 *       </pre></li>
 *
 *   <li><b>余弦相似度计算</b>：
 *       <pre>
 *   cos(A,B) = (A·B) / (|A| × |B|)
 *   由于 EmbeddingService 已做 L2 归一化（|A| = |B| = 1），
 *   所以 cos(A,B) = A·B —— 只需一次点积，省掉两次开方与除法
 *   ⚠️ 这个优化让计算量减少约 60%，在暴力检索下很有意义
 *       </pre></li>
 * </ol>
 *
 * <p><b>【业务边界处理】</b></p>
 * <table border="1">
 *   <tr><th>场景</th><th>处理</th></tr>
 *   <tr><td>向量库为空</td>
 *       <td>返回空列表 → 上层走兜底话术（<b>fail-safe</b>）</td></tr>
 *   <tr><td>维度不匹配（历史数据用了别的模型）</td>
 *       <td>⚠️ 跳过该条并打 WARN，<b>不让一条脏数据导致整个检索失败</b></td></tr>
 *   <tr><td>Redis 不可用</td>
 *       <td>抛异常 → 上层捕获后返回空列表 → 走兜底话术</td></tr>
 *   <tr><td>JSON 反序列化失败</td>
 *       <td>跳过该条并打 WARN（同上，隔离脏数据）</td></tr>
 *   <tr><td>写入时部分块失败</td>
 *       <td>返回成功数；调用方校验「成功数 == 预期数」，不一致则判定为失败，
 *           避免写入不完整的知识库</td></tr>
 * </table>
 *
 * <p><b>【并发扩大 10 倍会先出什么问题】</b></p>
 * <ol>
 *   <li><b>最先出问题：HGETALL 取回全量向量的网络传输</b>。
 *       1 万块 × 4KB = 40MB。<b>每次检索都要从 Redis 拉 40MB 到应用</b> ——
 *       这会让 Redis 带宽和应用内存瞬间爆掉。
 *       <b>应对</b>：这正是必须换 HNSW 索引的根本原因 ——
 *       索引把「计算」下沉到向量库内部，只返回 TopK 结果，
 *       网络传输从 40MB 降到几 KB。</li>
 *   <li><b>其次是 JSON 反序列化的 CPU 开销</b>。
 *       每次检索要反序列化 N 个 JSON 对象。
 *       10 万块时这部分开销远超相似度计算本身。
 *       <b>应对</b>：用二进制格式（如 Protobuf）替代 JSON，或换向量库。</li>
 *   <li><b>再次是应用的内存</b>。
 *       一次检索要把 N 个向量载入堆内存，高并发下会频繁 Full GC。
 *       <b>应对</b>：同 1，换向量库。</li>
 * </ol>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "biz.ai", name = "vector-store",
        havingValue = "redis", matchIfMissing = true)
public class RedisVectorStoreService implements VectorStoreService {

    private final RedisUtil redisUtil;
    private final RedisTemplate<String, Object> redisTemplate;
    private final EmbeddingService embeddingService;
    private final ObjectMapper objectMapper;

    /**
     * 向量 Key 前缀：{@code ai:vec:{docId}:{version}}
     */
    private static final String VECTOR_KEY_PREFIX = "ai:vec:";

    /**
     * 向量数据 TTL（30 天）
     * <p>⚠️ 必须有 TTL：否则文档下线后向量会永久占用 Redis 内存。</p>
     */
    private static final long VECTOR_TTL_SECONDS = 30 * 24 * 3600L;

    /**
     * 批量写入文档块。
     *
     * @param docId      文档 ID
     * @param docVersion 文档版本号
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

        String key = buildKey(docId, docVersion);
        int successCount = 0;

        // ⚠️ 逐条向量化而非批量：EmbeddingService 内部已做批量优化，
        //    这里逐条是为了「单条失败不影响其他块」——
        //    一个块向量化失败不应导致整个文档入库失败
        for (TextChunkService.Chunk chunk : chunks) {
            try {
                float[] vector = embeddingService.embed(chunk.content());

                VectorRecord record = new VectorRecord();
                record.setChunkId((long) chunk.index());
                record.setDocId(docId);
                record.setDocVersion(docVersion);
                record.setDocTitle(docTitle);
                record.setSectionPath(chunk.sectionPath());
                record.setContent(chunk.content());
                record.setVector(vector);

                redisUtil.hashPut(key, String.valueOf(chunk.index()), toJson(record));
                successCount++;

            } catch (Exception e) {
                log.error("[Redis向量库] 单个块写入失败: docId={}, chunkIndex={}",
                        docId, chunk.index(), e);
            }
        }

        // 设置 TTL
        redisUtil.expire(key, VECTOR_TTL_SECONDS);

        log.info("[Redis向量库] 写入完成: docId={}, version={}, 成功={}/{}",
                docId, docVersion, successCount, chunks.size());
        return successCount;
    }

    /**
     * 相似度检索（暴力计算余弦相似度）。
     *
     * @param query 查询文本
     * @param topK  召回数量
     * @return 检索结果（按相似度降序）
     */
    @Override
    public List<SearchResult> similaritySearch(String query, int topK) {
        if (query == null || query.isBlank()) {
            return List.of();
        }

        // ① 查询向量化（与写入用同一个模型，否则向量空间不一致）
        float[] queryVector = embeddingService.embed(query);

        // ② 扫描所有向量 Key
        // ⚠️ 这里用 KEYS 命令是【不推荐的】——它会阻塞 Redis。
        //    但本实现定位是「开发环境」，数据量小（通常 1~2 个文档）。
        //    生产应改用 SCAN 游标遍历，或直接用向量库。
        Set<String> keys = redisTemplate.keys(VECTOR_KEY_PREFIX + "*");
        if (keys == null || keys.isEmpty()) {
            log.debug("[Redis向量库] 向量库为空，返回空结果");
            return List.of();
        }

        List<SearchResult> candidates = new ArrayList<>();

        for (String key : keys) {
            Map<Object, Object> entries = redisUtil.hashGetAll(key);
            for (Object value : entries.values()) {
                try {
                    VectorRecord record = objectMapper.readValue(value.toString(), VectorRecord.class);

                    // ⚠️ 维度校验：历史数据可能用了别的模型，维度不同直接跳过，
                    //    避免抛异常导致整个检索失败
                    if (record.getVector() == null
                            || record.getVector().length != queryVector.length) {
                        log.warn("[Redis向量库] 向量维度不匹配，已跳过: chunkId={}, 库中={}, 查询={}",
                                record.getChunkId(),
                                record.getVector() == null ? 0 : record.getVector().length,
                                queryVector.length);
                        continue;
                    }

                    double score = cosineSimilarity(queryVector, record.getVector());
                    candidates.add(new SearchResult(
                            record.getChunkId(), record.getDocId(), record.getDocTitle(),
                            record.getSectionPath(), record.getContent(), score));

                } catch (Exception e) {
                    // 隔离脏数据：单条解析失败不影响其他结果
                    log.warn("[Redis向量库] 单条记录解析失败，已跳过: key={}", key, e);
                }
            }
        }

        // ③ 排序取 TopK
        candidates.sort(Comparator.comparingDouble(SearchResult::score).reversed());
        List<SearchResult> results = candidates.size() > topK
                ? candidates.subList(0, topK) : candidates;

        log.debug("[Redis向量库] 检索完成: 候选={}, 返回={}, Top1分数={}",
                candidates.size(), results.size(),
                results.isEmpty() ? "无" : String.format("%.4f", results.get(0).score()));

        return new ArrayList<>(results);
    }

    /**
     * 按文档 ID 删除所有向量。
     *
     * @param docId 文档 ID
     * @return 删除的 Key 数量
     */
    @Override
    public int deleteByDocId(Long docId) {
        Set<String> keys = redisTemplate.keys(VECTOR_KEY_PREFIX + docId + ":*");
        if (keys == null || keys.isEmpty()) {
            return 0;
        }
        Long deleted = redisUtil.delete(keys);
        log.info("[Redis向量库] 已删除文档向量: docId={}, keyCount={}", docId, deleted);
        return deleted == null ? 0 : deleted.intValue();
    }

    /**
     * 实现类型。
     *
     * @return {@code redis}
     */
    @Override
    public String getType() {
        return "redis";
    }

    // ==================================================================================
    //  私有方法
    // ==================================================================================

    /**
     * 构建向量 Key。
     *
     * @param docId      文档 ID
     * @param docVersion 版本号
     * @return Key
     */
    private String buildKey(Long docId, Integer docVersion) {
        return VECTOR_KEY_PREFIX + docId + ":" + (docVersion == null ? 0 : docVersion);
    }

    /**
     * 计算余弦相似度。
     *
     * <p>⚠️ 因向量已 L2 归一化，直接点积即为余弦相似度，
     * 省掉两次开方与一次除法。</p>
     *
     * @param a 向量 A
     * @param b 向量 B
     * @return 相似度（-1 ~ 1）
     */
    private double cosineSimilarity(float[] a, float[] b) {
        double dot = 0;
        for (int i = 0; i < a.length; i++) {
            dot += (double) a[i] * b[i];
        }
        // 归一化向量：点积即余弦
        return dot;
    }

    /**
     * 对象转 JSON。
     *
     * @param obj 对象
     * @return JSON 字符串
     */
    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            throw new IllegalStateException("向量记录序列化失败", e);
        }
    }

    /**
     * 向量记录（存储结构）。
     */
    @Data
    public static class VectorRecord {
        private Long chunkId;
        private Long docId;
        private Integer docVersion;
        private String docTitle;
        private String sectionPath;
        private String content;
        private float[] vector;
    }
}
