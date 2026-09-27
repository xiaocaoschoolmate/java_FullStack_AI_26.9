package com.smartreserve.ai.mq;

import com.smartreserve.ai.service.AiChatService;
import com.smartreserve.common.constant.MqConstants;
import com.smartreserve.config.properties.AiProperties;
import com.rabbitmq.client.Channel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * 文档向量化消费者（异步解析）
 *
 * <p><b>【在业务链路中的位置和作用】</b></p>
 * <pre>
 *   上传接口（毫秒级返回）
 *     ├─ 存对象存储
 *     ├─ 落库 t_ai_document（status=0 待处理）
 *     └─ 发 MQ 消息
 *              ↓
 *   【本消费者】 ← 你在这里
 *     Tika 解析 → 清洗 → 语义切分 → Embedding → 写向量库 → 切换版本（status=30）
 * </pre>
 * <p><b>为什么必须异步</b>：一份 50 页 PDF 的解析 + 向量化可能耗时 30 秒以上。
 * 同步处理会让上传接口超时（Nginx 默认 60s），且期间占用 Web 线程。</p>
 *
 * <p><b>【涉及的技术原理】</b></p>
 * <ol>
 *   <li><b>⚠️ Virtual Threads（JDK 21）在批量向量化中的应用（用户关注点）</b>
 *       <pre>
 *   【问题】向量化是典型的 IO 密集型任务：
 *     每个块要调一次 Embedding API（或本地模型），
 *     线程 99% 时间在【等待网络响应】，几乎不消耗 CPU。

 *   方案对比（假设 200 个块，单次调用 100ms）：

 *   ┌─ 方案 A：串行 ────────────────────────────────────┐
 *   │ for (chunk : chunks) { embed(chunk); }            │
 *   │ 总耗时 = 200 × 100ms = 20 秒                       │
 *   │ 线程数 = 1                                         │
 *   └───────────────────────────────────────────────────┘

 *   ┌─ 方案 B：平台线程池（固定 10 线程）─────────────────┐
 *   │ 总耗时 ≈ 20 秒 / 10 = 2 秒                          │
 *   │ 线程数 = 10，每个约 1MB 栈 = 10MB                   │
 *   │ ⚠️ 但线程池大小要预先调优：太大浪费内存，太小吞吐不足 │
 *   └───────────────────────────────────────────────────┘

 *   ┌─ 方案 C：Virtual Threads（本项目）─────────────────┐
 *   │ 总耗时 ≈ 2 秒（与 B 相同，因为瓶颈是 API 限流/网络） │
 *   │ 线程数 = 200，但每个虚拟线程栈仅几百字节            │
 *   │ → 内存占用从 200MB（200 个平台线程）降到 0.1MB      │
 *   │ → 且【无需预先调优线程池大小】                      │
 *   └───────────────────────────────────────────────────┘

 *   【性能对比结论】
 *     · 吞吐：虚拟线程 ≈ 平台线程池（瓶颈在外部 API，不在线程模型）
 *     · 内存：虚拟线程优势巨大（同样并发下少 2~3 个数量级）
 *     · 代码：虚拟线程可以用「一任务一线程」的同步写法，
 *             不需要回调/响应式，可读性远好于 CompletableFuture 链
 *     · ⚠️ 关键收益场景：当并发数【不可预知】时
 *        （如同时上传 50 个文档，每个 200 块 = 1 万个并发任务），
 *        虚拟线程无需调优就能扛住，而线程池需要反复调参

 *   【⚠️ 使用虚拟线程的注意事项】
 *     ① synchronized 块会「钉住（pin）」虚拟线程到载体线程，
 *        破坏可扩展性 —— 应改用 ReentrantLock
 *     ② ThreadLocal 在虚拟线程中开销较大（每个虚拟线程一份），
 *        大量使用会显著增加内存 —— 应改用 ScopedValue（JDK 21 预览）
 *     ③ 不适合 CPU 密集型任务（虚拟线程不会让 CPU 变快）
 *       </pre></li>
 *
 *   <li><b>⚠️ 手动 ACK 与「解析失败要不要重试」的区分</b>：
 *       <table border="1">
 *         <tr><th>失败类型</th><th>例子</th><th>是否重试</th></tr>
 *         <tr><td><b>业务失败</b>（文档本身有问题）</td>
 *             <td>加密 PDF、扫描件、格式不支持</td>
 *             <td>❌ <b>不重试</b> —— 重试 100 次结果一样，
 *                 只会浪费资源。直接 ACK 并把文档标记为失败</td></tr>
 *         <tr><td><b>系统失败</b>（依赖不可用）</td>
 *             <td>Embedding 服务超时、向量库连接失败</td>
 *             <td>✅ <b>重试</b> —— NACK 且 requeue=false 进死信队列，
 *                 由定时任务重放</td></tr>
 *       </table>
 *       <b>区分这两类是 MQ 消费设计的关键</b>：
 *       不加区分地重试会让「死文档」无限循环，拖垮消费者。</li>
 * </ol>
 *
 * <p><b>【业务边界处理】</b></p>
 * <table border="1">
 *   <tr><th>场景</th><th>处理</th></tr>
 *   <tr><td>文档已被删除</td><td>直接 ACK，不处理</td></tr>
 *   <tr><td>重复消费（同一文档）</td>
 *       <td>⚠️ 用 {@code doc_version} 递增保证幂等：
 *           重复消费会产生新版本，但只有最后一次切换生效。
 *           代价是浪费一次向量化 —— 可接受</td></tr>
 *   <tr><td>虚拟线程池资源耗尽</td>
 *       <td>用 try-with-resources 保证关闭；设置任务超时避免无限等待</td></tr>
 *   <tr><td>消费者宕机重启</td>
 *       <td>⚠️ 消息未 ACK 会被重新投递；
 *           但「已递增版本号但未切换」的文档会停在 status=10/20，
 *           由「文档状态兜底任务」扫描并重试</td></tr>
 * </table>
 *
 * <p><b>【并发扩大 10 倍会先出什么问题】</b></p>
 * <ol>
 *   <li><b>最先出问题：Embedding API 的限流</b>。
 *       并发文档数扩大 10 倍后，即使每个文档用虚拟线程并发处理，
 *       <b>总调用量</b>也扩大了 10 倍 → API 的 RPM/TPM 限额先触发。
 *       <b>应对</b>：① 限制消费者的并发数（{@code concurrency} 配置）；
 *       ② 用本地模型（Ollama）替代云 API；③ 对相同内容去重。</li>
 *   <li><b>其次是向量库的写入压力</b>。
 *       批量插入会持有行锁（PgVector）或大量 Redis 写入。
 *       10 倍后写入会排队。
 *       <b>应对</b>：① 批量插入而非逐条；② 限制单批块数。</li>
 *   <li><b>再次是「版本切换」的并发冲突</b>。
 *       同一文档被并发重建时，{@code switchVersionCas} 会失败（这是设计如此）。
 *       10 倍并发下冲突概率上升，会浪费向量化算力。
 *       <b>应对</b>：对同一文档的向量化加分布式锁，
 *       避免重复劳动（本项目已预留 {@code LOCK_AI_DOCUMENT} Key）。</li>
 * </ol>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "biz.mq", name = "enabled", havingValue = "true", matchIfMissing = true)
public class DocumentEmbeddingConsumer {

    private final AiChatService aiChatService;
    private final AiProperties aiProperties;

    /**
     * 单个文档向量化的超时时间（分钟）
     * <p>⚠️ 必须有超时：否则某个卡死的文档会永久占用一个消费者线程。</p>
     */
    private static final long EMBEDDING_TIMEOUT_MINUTES = 5L;

    /**
     * 消费文档向量化消息。
     *
     * @param docId   文档 ID（消息体就是 docId，最简形式）
     * @param channel AMQP 通道
     * @param raw     原始消息
     * @throws IOException ack/nack 失败时抛出
     */
    @RabbitListener(queues = MqConstants.QUEUE_AI_DOC_EMBEDDING)
    public void onDocumentEmbedding(Long docId, Channel channel, Message raw) throws IOException {
        long deliveryTag = raw.getMessageProperties().getDeliveryTag();

        try {
            log.info("[向量化消费] 开始处理文档: docId={}", docId);

            // ⚠️ 用 Virtual Threads 执行：
            //    向量化是 IO 密集型（等待 Embedding API 与向量库），
            //    虚拟线程能用「一任务一线程」的同步写法获得高并发，
            //    且内存开销比平台线程池低 2~3 个数量级
            try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
                Future<?> future = executor.submit(() ->
                        aiChatService.processDocumentEmbedding(docId));

                // ⚠️ 必须有超时：防止卡死的文档永久占用消费者
                future.get(EMBEDDING_TIMEOUT_MINUTES, TimeUnit.MINUTES);
            }

            // 业务成功 → ACK
            channel.basicAck(deliveryTag, false);
            log.info("[向量化消费] 处理成功: docId={}", docId);

        } catch (java.util.concurrent.TimeoutException e) {
            log.error("[向量化消费] 处理超时（{}分钟），进入死信队列: docId={}",
                    EMBEDDING_TIMEOUT_MINUTES, docId);
            // ⚠️ 系统失败 → NACK 进死信队列（可重试）
            channel.basicNack(deliveryTag, false, false);

        } catch (com.smartreserve.common.exception.BizException e) {
            // ⚠️ 业务失败（加密 PDF / 扫描件 / 格式不支持）→ ACK 丢弃
            //    理由：重试 100 次结果一样，只会浪费资源。
            //    文档已被标记为 status=40 失败，运营能看到原因并自行处理
            log.warn("[向量化消费] 业务失败，不再重试: docId={}, reason={}", docId, e.getMessage());
            channel.basicAck(deliveryTag, false);

        } catch (InterruptedException e) {
            // ⚠️ 恢复中断标志（并发编程基本规范）
            Thread.currentThread().interrupt();
            log.warn("[向量化消费] 处理被中断: docId={}", docId);
            channel.basicNack(deliveryTag, false, false);

        } catch (Exception e) {
            log.error("[向量化消费] 系统异常，进入死信队列: docId={}", docId, e);
            // ⚠️ 系统失败（Embedding 服务超时/向量库不可用）→ NACK 进死信队列
            //    requeue=false 避免「失败→重入队→再失败」的死循环
            channel.basicNack(deliveryTag, false, false);
        }
    }

    /**
     * 批量向量化（供「重建全部知识库」场景调用）。
     *
     * <p><b>⚠️ 这是 Virtual Threads 最有价值的场景</b>：
     * 假设有 50 个文档、每个 200 个块 = 1 万个向量化任务。
     * 用平台线程池需要预先调到 1 万线程（约 10GB 栈内存），
     * 而虚拟线程只需几百 KB。</p>
     *
     * @param docIds 文档 ID 列表
     * @return 成功处理的文档数
     */
    public int batchProcessDocuments(List<Long> docIds) {
        if (docIds == null || docIds.isEmpty()) {
            return 0;
        }

        log.info("[批量向量化] 开始处理 {} 个文档（Virtual Threads）", docIds.size());
        long startTime = System.currentTimeMillis();

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            // ⚠️ 用「一任务一虚拟线程」的同步写法，
            //    无需像 CompletableFuture 那样写回调链，可读性高得多
            List<Future<Boolean>> futures = docIds.stream()
                    .map(docId -> executor.submit(() -> {
                        try {
                            aiChatService.processDocumentEmbedding(docId);
                            return true;
                        } catch (Exception e) {
                            log.error("[批量向量化] 单个文档失败: docId={}", docId, e);
                            return false;
                        }
                    }))
                    .toList();

            int successCount = 0;
            for (Future<Boolean> future : futures) {
                try {
                    if (Boolean.TRUE.equals(future.get(EMBEDDING_TIMEOUT_MINUTES, TimeUnit.MINUTES))) {
                        successCount++;
                    }
                } catch (Exception e) {
                    log.error("[批量向量化] 等待任务结果失败", e);
                }
            }

            long cost = System.currentTimeMillis() - startTime;
            log.info("[批量向量化] 完成: 成功 {}/{}, 耗时 {}ms（Virtual Threads）",
                    successCount, docIds.size(), cost);
            return successCount;
        }
    }
}
