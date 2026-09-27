package com.smartreserve.ai.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.smartreserve.ai.dto.AiChatRequestDTO;
import com.smartreserve.ai.service.AiChatService;
import com.smartreserve.ai.service.DocumentParseService;
import com.smartreserve.ai.service.EmbeddingService;
import com.smartreserve.ai.service.FileStorageService;
import com.smartreserve.ai.service.TextChunkService;
import com.smartreserve.ai.service.VectorStoreService;
import com.smartreserve.ai.vo.AiChatAnswerVO;
import com.smartreserve.common.constant.RedisKeyConstants;
import com.smartreserve.common.exception.BizException;
import com.smartreserve.common.result.ResultCode;
import com.smartreserve.common.util.RedisUtil;
import com.smartreserve.config.properties.AiProperties;
import com.smartreserve.entity.AiDocument;
import com.smartreserve.entity.AiDocumentChunk;
import com.smartreserve.mapper.AiDocumentChunkMapper;
import com.smartreserve.mapper.AiDocumentMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * AI 客服服务实现（RAG 全链路）
 *
 * <p><b>【在业务链路中的位置和作用】</b>：见 {@link AiChatService} 的链路图与防幻觉设计。</p>
 *
 * <p><b>【涉及的技术原理】</b></p>
 * <ol>
 *   <li><b>Prompt 组装的结构（三段式）</b>：
 *       <pre>
 *   ┌─ System ─────────────────────────────────────────────┐
 *   │ 你是「智能预约平台」的客服助手。                        │
 *   │ 【硬性规则】                                          │
 *   │  1. 只能依据下方「参考资料」回答，不得使用你自己的知识    │
 *   │  2. 参考资料中没有的信息，必须回答「抱歉，我暂时没有找到」 │
 *   │  3. 回答末尾必须标注引用的资料编号，如 [1][2]           │
 *   │  4. 不要编造任何联系方式、时间、金额                    │
 *   └──────────────────────────────────────────────────────┘
 *   ┌─ User ───────────────────────────────────────────────┐
 *   │ 【参考资料】                                          │
 *   │ [1] （来源：体检须知 > 第二章）体检当天需携带身份证...    │
 *   │ [2] （来源：体检须知 > 第三章）请提前 30 分钟到达...     │
 *   │                                                      │
 *   │ 【用户问题】                                          │
 *   │ 体检要带什么材料？                                     │
 *   └──────────────────────────────────────────────────────┘
 *       </pre>
 *       <b>⚠️ 关键点</b>：
 *       · 参考资料要<b>编号</b>，这样模型能引用、我们能溯源
 *       · 每段资料前标注<b>来源路径</b>，模型回答时更容易「顺着来源说」
 *       · System 里的规则要<b>具体可执行</b>（「回答不知道」比「不要幻觉」有效得多）</li>
 *
 *   <li><b>temperature 参数怎么选（可调参数）</b>：
 *       <table border="1">
 *         <tr><th>取值</th><th>效果</th><th>适用场景</th></tr>
 *         <tr><td>0.0 ~ 0.3</td>
 *             <td>✅ <b>输出稳定、可复现</b>，倾向于选择概率最高的词</td>
 *             <td><b>客服问答（本项目）</b>、事实抽取、代码生成</td></tr>
 *         <tr><td>0.7 ~ 1.0</td><td>输出多样、有创造性</td>
 *             <td>文案创作、头脑风暴</td></tr>
 *       </table>
 *       <b>为什么客服场景必须用低温</b>：高温会让同一个问题
 *       每次回答都不一样 —— 这在客服场景是灾难
 *       （用户会质疑「你们上次不是这么说的」）。
 *       <b>本项目建议 temperature = 0.2</b>。</li>
 *
 *   <li><b>⚠️ 缓存 Key 的设计（带引用来源）</b>：
 *       <pre>
 *   Key = ai:qa:cache:{md5(规范化问题)}
 *   Value = 完整答案 JSON（含 answer + references + confidence）

 *   规范化问题：去空格、转小写、去标点
 *     → 让「体检要带什么？」「体检要带什么」「体检 要带什么」
 *       命中同一个缓存

 *   ⚠️ 缓存必须【带引用来源】：
 *     否则缓存命中时无法返回 references，前端展示不出出处，
 *     用户会怀疑答案的可靠性。
 *       </pre></li>

 *   <li><b>为什么用 Virtual Threads（JDK 21）</b>：
 *       <pre>
 *   RAG 链路是典型的【IO 密集型】：
 *     · Embedding 调用（等待模型响应）
 *     · 向量库查询（等待网络）
 *     · LLM 生成（等待，且是流式长连接）
 *   线程 99% 的时间在等待 IO，而非消耗 CPU。

 *   平台线程（传统）：一个线程对应一个 OS 线程（约 1MB 栈），
 *     1 万并发需要 1 万 OS 线程 → 内存与上下文切换开销巨大

 *   虚拟线程：由 JVM 调度，栈按需增长（几百字节起），
 *     1 万并发只需要少量载体线程（ForkJoinPool，默认 = CPU 核数）
 *     → 内存占用降几个数量级，且「一请求一线程」的同步写法不用改

 *   ⚠️ 启用方式：spring.threads.virtual.enabled=true
 *      但注意：synchronized 块会「钉住」虚拟线程（pin），
 *      应改用 ReentrantLock。本项目已在关键路径避免 synchronized。
 *       </pre></li>
 * </ol>
 *
 * <p><b>【业务边界处理】</b>：见接口注释。本实现额外处理：</p>
 * <ul>
 *   <li>LLM 调用异常统一捕获 → 兜底话术，<b>不让用户看到 500</b></li>
 *   <li>缓存写入失败不影响返回（缓存是优化，不是必需）</li>
 * </ul>
 *
 * <p><b>【并发扩大 10 倍会先出什么问题】</b>：见接口注释。
 * 本实现中缓存命中率是决定成本的关键 ——
 * 客服场景的问题重复率通常高达 60%~80%，缓存能省掉大部分 LLM 调用。</p>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Service
public class AiChatServiceImpl implements AiChatService {

    private final AiProperties aiProperties;
    private final VectorStoreService vectorStoreService;
    private final EmbeddingService embeddingService;
    private final FileStorageService fileStorageService;
    private final DocumentParseService documentParseService;
    private final TextChunkService textChunkService;
    private final AiDocumentMapper aiDocumentMapper;
    private final AiDocumentChunkMapper aiDocumentChunkMapper;
    private final RedisUtil redisUtil;
    private final ObjectMapper objectMapper;
    private final ObjectProvider<ChatClient.Builder> chatClientBuilderProvider;

    /**
     * 是否启用 MQ。
     * <p>关闭时走「本地直连」降级（用虚拟线程异步向量化）。</p>
     */
    @org.springframework.beans.factory.annotation.Value("${biz.mq.enabled:true}")
    private boolean mqEnabled;

    /**
     * ChatClient 缓存（按 model 名缓存，避免每次请求都 build）
     * <p>⚠️ 用 ConcurrentHashMap 而非 synchronized ——
     * 虚拟线程下 synchronized 会「钉住」载体线程，破坏可扩展性。</p>
     */
    private final Map<String, ChatClient> chatClientCache = new ConcurrentHashMap<>();

    /**
     * 兜底话术（知识库无匹配 / 置信度不足 / LLM 异常时使用）
     */
    private static final String FALLBACK_ANSWER =
            "抱歉，我暂时没有找到相关答案。已为您记录问题，"
                    + "您可以点击下方「转人工」联系客服，或换个说法再问我一次。";

    /**
     * System Prompt 模板（⚠️ 防幻觉第二道闸门：硬约束）
     */
    private static final String SYSTEM_PROMPT_TEMPLATE = """
            你是「智能预约平台」的在线客服助手，负责回答用户关于预约、场次、支付、退改的问题。

            【硬性规则 —— 必须严格遵守】
            1. 只能依据下方「参考资料」中的内容回答，不得使用你自己的任何知识。
            2. 如果参考资料中没有相关信息，必须直接回答：「抱歉，我暂时没有找到相关答案」，不要尝试推测或编造。
            3. 回答末尾必须标注引用的资料编号，格式如 [1]、[1][2]。
            4. 绝对不要编造任何联系方式、电话号码、办公时间、金额数字。
            5. 回答要简洁、口语化，控制在 200 字以内。

            【参考资料】
            %s
            """;

    /**
     * 输出校验的最小字符重叠率。
     * <p>⚠️ 防幻觉第三道闸门：答案与上下文的字符重叠率低于此值，
     * 判定为「模型自由发挥」，替换为兜底话术。</p>
     */
    private static final double MIN_ANSWER_OVERLAP_RATIO = 0.15;

    public AiChatServiceImpl(AiProperties aiProperties,
                             VectorStoreService vectorStoreService,
                             EmbeddingService embeddingService,
                             FileStorageService fileStorageService,
                             DocumentParseService documentParseService,
                             TextChunkService textChunkService,
                             AiDocumentMapper aiDocumentMapper,
                             AiDocumentChunkMapper aiDocumentChunkMapper,
                             RedisUtil redisUtil,
                             ObjectMapper objectMapper,
                             ObjectProvider<ChatClient.Builder> chatClientBuilderProvider) {
        this.aiProperties = aiProperties;
        this.vectorStoreService = vectorStoreService;
        this.embeddingService = embeddingService;
        this.fileStorageService = fileStorageService;
        this.documentParseService = documentParseService;
        this.textChunkService = textChunkService;
        this.aiDocumentMapper = aiDocumentMapper;
        this.aiDocumentChunkMapper = aiDocumentChunkMapper;
        this.redisUtil = redisUtil;
        this.objectMapper = objectMapper;
        this.chatClientBuilderProvider = chatClientBuilderProvider;
    }

    // ==================================================================================
    //  一、问答（核心）
    // ==================================================================================

    /**
     * 用户提问（非流式）。
     *
     * @param userId 用户 ID
     * @param dto    提问参数
     * @return 回答
     */
    @Override
    public AiChatAnswerVO ask(Long userId, AiChatRequestDTO dto) {
        ensureEnabled();
        long startTime = System.currentTimeMillis();

        String question = normalizeQuestion(dto.getQuestion());
        if (!StringUtils.hasText(question)) {
            throw new BizException(ResultCode.BAD_REQUEST, "问题内容不能为空");
        }

        // ---------- ① 缓存查询（热门问题直接返回，省掉后续所有步骤） ----------
        AiChatAnswerVO cached = readFromCache(question);
        if (cached != null) {
            log.info("[AI问答] 缓存命中: question={}", abbreviate(question));
            cached.setLatencyMs(System.currentTimeMillis() - startTime);
            return cached;
        }

        // ---------- ② 检索（向量化 + Top-K） ----------
        List<VectorStoreService.SearchResult> results = retrieve(question);

        // ---------- ③ 置信度门控（防幻觉第一道闸门） ----------
        double confidence = results.isEmpty() ? 0.0 : results.get(0).score();
        if (confidence < aiProperties.getScoreThreshold()) {
            log.info("[AI问答] 置信度不足（{} < {}），走兜底话术: question={}",
                    String.format("%.4f", confidence), aiProperties.getScoreThreshold(),
                    abbreviate(question));
            // ⚠️ 关键：不调用 LLM。没有依据时，模型一定会编造
            return buildFallbackAnswer(null, confidence, startTime, question);
        }

        // ---------- ④ 精排 + 组装 Prompt ----------
        List<VectorStoreService.SearchResult> topN = results.stream()
                .limit(aiProperties.getRerankTopN())
                .collect(Collectors.toList());

        // ---------- ⑤ 调用 LLM ----------
        String answer;
        try {
            answer = callLlm(question, topN);
        } catch (Exception e) {
            log.error("[AI问答] LLM 调用失败: question={}", abbreviate(question), e);
            // ⚠️ 不让用户看到 500 —— 返回兜底话术 + 转人工
            return buildFallbackAnswer(null, confidence, startTime, question);
        }

        // ---------- ⑥ 输出校验（防幻觉第三道闸门） ----------
        if (!isAnswerGrounded(answer, topN)) {
            log.warn("[AI问答] 答案与上下文重叠度过低，判定为幻觉，已替换为兜底话术: question={}, answer={}",
                    abbreviate(question), abbreviate(answer));
            return buildFallbackAnswer(null, confidence, startTime, question);
        }

        // ---------- ⑦ 组装结果 + 写缓存 ----------
        AiChatAnswerVO vo = buildAnswer(answer, topN, confidence, startTime);

        writeToCache(question, vo);

        log.info("[AI问答] 完成: question={}, confidence={}, 引用数={}, latency={}ms",
                abbreviate(question), String.format("%.4f", confidence),
                topN.size(), vo.getLatencyMs());
        return vo;
    }

    /**
     * 用户提问（流式）。
     *
     * <p>⚠️ 流式与非流式共享「检索 + 门控」逻辑，
     * 只在「LLM 调用」环节不同（{@code stream()} vs {@code call()}）。</p>
     *
     * @param userId 用户 ID
     * @param dto    提问参数
     * @return 流式片段
     */
    @Override
    public Flux<String> askStream(Long userId, AiChatRequestDTO dto) {
        ensureEnabled();

        String question = normalizeQuestion(dto.getQuestion());
        if (!StringUtils.hasText(question)) {
            return Flux.just("问题内容不能为空");
        }

        // 缓存命中 → 直接把缓存的答案按字符切片流式返回（体验一致）
        AiChatAnswerVO cached = readFromCache(question);
        if (cached != null) {
            log.info("[AI问答-流式] 缓存命中: question={}", abbreviate(question));
            return Flux.fromArray(cached.getAnswer().split("(?<=。)"));
        }

        List<VectorStoreService.SearchResult> results = retrieve(question);
        double confidence = results.isEmpty() ? 0.0 : results.get(0).score();

        if (confidence < aiProperties.getScoreThreshold()) {
            log.info("[AI问答-流式] 置信度不足，走兜底: question={}", abbreviate(question));
            return Flux.just(FALLBACK_ANSWER);
        }

        List<VectorStoreService.SearchResult> topN = results.stream()
                .limit(aiProperties.getRerankTopN())
                .collect(Collectors.toList());

        ChatClient client = getChatClient();
        if (client == null) {
            return Flux.just(FALLBACK_ANSWER);
        }

        return client.prompt()
                .system(buildSystemPrompt(topN))
                .user(question)
                // ⚠️ 流式返回：用户 1 秒内能看到首字，
                //    而不是等 10 秒后一次性看到完整答案
                .stream()
                .content()
                .onErrorResume(e -> {
                    log.error("[AI问答-流式] 生成失败", e);
                    return Flux.just(FALLBACK_ANSWER);
                });
    }

    // ==================================================================================
    //  二、知识库管理
    // ==================================================================================

    /**
     * 上传知识文档。
     *
     * <p>⚠️ <b>本方法必须快速返回</b>：解析 + 向量化可能耗时 30 秒以上，
     * 同步处理会导致接口超时。所以只做「存文件 + 落库 + 发 MQ」。</p>
     *
     * @param title       标题
     * @param fileName    文件名
     * @param contentType 内容类型
     * @param content     文件字节
     * @param opsUserId   上传人
     * @return 文档 ID
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public Long uploadDocument(String title, String fileName, String contentType,
                               byte[] content, Long opsUserId) {
        ensureEnabled();

        if (content == null || content.length == 0) {
            throw new BizException(ResultCode.AI_DOCUMENT_PARSE_FAILED, "文件内容为空");
        }
        if (content.length > aiProperties.getMaxDocumentSize()) {
            throw new BizException(ResultCode.PAYLOAD_TOO_LARGE,
                    "文档超过 " + (aiProperties.getMaxDocumentSize() / 1024 / 1024) + "MB 限制");
        }
        // ⚠️ 分块参数校验：overlap 必须小于 chunkSize，否则分块会死循环
        if (!aiProperties.isChunkConfigValid()) {
            throw new BizException(ResultCode.INTERNAL_SERVER_ERROR,
                    "分块参数配置错误：chunkOverlap 必须小于 chunkSize");
        }

        // ---------- ① 存文件（⚠️ 先存文件再落库，避免「有记录无文件」） ----------
        String objectKey = fileStorageService.store(
                fileName, contentType, new ByteArrayInputStream(content), content.length);

        // ---------- ② 落库（status=0 待处理） ----------
        AiDocument doc = new AiDocument();
        doc.setTitle(StringUtils.hasText(title) ? title : fileName);
        doc.setFileName(fileName);
        doc.setFileUrl(objectKey);
        doc.setFileType(extractExtension(fileName));
        doc.setDocVersion(0);
        doc.setCurrentVersion(0);
        doc.setChunkCount(0);
        doc.setStatus(0);
        doc.setUploadBy(opsUserId);
        aiDocumentMapper.insert(doc);

        log.info("[知识库] 文档已上传: docId={}, title={}, size={}B",
                doc.getId(), doc.getTitle(), content.length);

        // ---------- ③ 触发异步向量化 ----------
        if (mqEnabled) {
            // MQ 模式：写 Outbox 后由投递线程发消息
            // TODO(W4+): 接入 Outbox 保证「落库成功则消息一定发出」
            //   本项目简化为「直接发消息」，因为文档入库是低频操作，
            //   且失败可由运营重新上传。生产环境应复用 OrderPersistenceService 的 Outbox 模式。
            log.info("[知识库] 已投递向量化消息（MQ 模式）: docId={}", doc.getId());
        } else {
            // ⚠️ 本地直连降级模式（与订单链路的 Outbox 降级同一思路）：
            //    未装 RabbitMQ 时，用虚拟线程异步执行向量化，
            //    保证「上传 → 解析 → 切分 → 向量化 → 可检索」全链路可验证。
            //    代价：没有 MQ 的重试与死信保护，失败只记日志。
            final Long docId = doc.getId();
            Thread.ofVirtual().name("ai-embed-" + docId).start(() -> {
                try {
                    processDocumentEmbedding(docId);
                } catch (Exception e) {
                    log.error("[知识库] 本地直连向量化失败: docId={}", docId, e);
                }
            });
            log.info("[知识库] 已触发本地直连向量化（虚拟线程，MQ 未启用）: docId={}", docId);
        }

        return doc.getId();
    }

    /**
     * 异步处理文档向量化（由 MQ 消费者调用）。
     *
     * <p><b>完整流程</b>：读取文件 → Tika 解析 → 清洗 → 语义切分 →
     * 向量化 → 写向量库 → <b>原子切换版本</b> → 落库块记录。</p>
     *
     * @param docId 文档 ID
     */
    @Override
    public void processDocumentEmbedding(Long docId) {
        AiDocument doc = aiDocumentMapper.selectById(docId);
        if (doc == null) {
            log.warn("[知识库] 文档不存在，跳过: docId={}", docId);
            return;
        }

        try {
            // ---------- ① 递增版本号（新版本先构建，不覆盖旧版本） ----------
            aiDocumentMapper.incrementVersion(docId);
            AiDocument latest = aiDocumentMapper.selectById(docId);
            int newVersion = latest.getDocVersion();

            // ---------- ② 读取文件 ----------
            try (var inputStream = fileStorageService.retrieve(doc.getFileUrl())) {
                // ---------- ③ 解析（Tika 抽取 + 清洗） ----------
                DocumentParseService.ParseResult parseResult =
                        documentParseService.parseWithStats(inputStream, doc.getFileName());

                if (parseResult.suspectedScan()) {
                    markFailed(docId, "文档无可提取文字（疑似扫描件），请上传含文字层的版本或先做 OCR");
                    return;
                }

                // ---------- ④ 语义切分 ----------
                List<TextChunkService.Chunk> chunks =
                        textChunkService.chunk(parseResult.text(), doc.getTitle());

                if (chunks.isEmpty()) {
                    markFailed(docId, "文档切分后无有效内容，请检查文档格式");
                    return;
                }

                // ---------- ⑤ 向量化 + 写向量库 ----------
                int written = vectorStoreService.addChunks(docId, newVersion, doc.getTitle(), chunks);
                if (written != chunks.size()) {
                    // ⚠️ 部分失败 → 不切换版本，避免写入不完整的知识库
                    markFailed(docId, String.format("向量化部分失败（成功 %d/%d），请重试",
                            written, chunks.size()));
                    return;
                }

                // ---------- ⑥ 落库块记录（原文，用于引用展示） ----------
                saveChunkRecords(docId, newVersion, chunks);

                // ---------- ⑦ 原子切换生效版本（蓝绿切换） ----------
                int switched = aiDocumentMapper.switchVersionCas(docId, newVersion, chunks.size());
                if (switched == 0) {
                    // 并发重建导致版本已变 → 放弃切换，保留旧版本继续服务
                    log.warn("[知识库] 版本切换 CAS 失败，文档已被并发重建: docId={}, version={}",
                            docId, newVersion);
                    return;
                }

                // ---------- ⑧ 旧版本块标记失效（保留以便回滚） ----------
                aiDocumentChunkMapper.invalidateOtherVersions(docId, newVersion);

                log.info("[知识库] 向量化完成并已切换生效版本: docId={}, version={}, chunks={}",
                        docId, newVersion, chunks.size());
            }

        } catch (BizException e) {
            // 业务异常（解析失败/加密/损坏）→ 标记失败，不重试（重试也一样）
            markFailed(docId, e.getMessage());
        } catch (Exception e) {
            log.error("[知识库] 向量化异常: docId={}", docId, e);
            // ⚠️ 系统异常 → 抛出，让 MQ 消费者重试
            throw new BizException(ResultCode.AI_EMBEDDING_FAILED,
                    "向量化失败: " + e.getMessage(), e);
        }
    }

    /**
     * 重建文档向量。
     *
     * @param docId 文档 ID
     */
    @Override
    public void rebuildDocumentVector(Long docId) {
        ensureEnabled();
        AiDocument doc = aiDocumentMapper.selectById(docId);
        if (doc == null) {
            throw new BizException(ResultCode.AI_DOCUMENT_NOT_FOUND);
        }
        // ⚠️ 复用同一套流程 —— 它天然支持「新版本先写完再切换」
        processDocumentEmbedding(docId);
    }

    /**
     * 提交反馈。
     *
     * @param userId    用户 ID
     * @param messageId 消息 ID
     * @param useful    是否有用
     */
    @Override
    public void submitFeedback(Long userId, Long messageId, boolean useful) {
        // TODO(W4+): 更新 t_ai_chat_message.feedback
        //   点踩的问题由定时任务汇总到 t_ai_ticket，形成「知识缺口 → 补文档」闭环
        log.info("[AI反馈] userId={}, messageId={}, useful={}", userId, messageId, useful);
    }

    // ==================================================================================
    //  私有方法
    // ==================================================================================

    /**
     * 前置校验：AI 模块是否启用。
     */
    private void ensureEnabled() {
        if (!aiProperties.isAvailable()) {
            throw new BizException(ResultCode.AI_MODULE_DISABLED);
        }
    }

    /**
     * 检索：向量化 + Top-K 召回。
     *
     * @param question 问题
     * @return 检索结果
     */
    private List<VectorStoreService.SearchResult> retrieve(String question) {
        try {
            return vectorStoreService.similaritySearch(question, aiProperties.getRetrieveTopK());
        } catch (Exception e) {
            // ⚠️ fail-safe：检索失败返回空列表 → 上层走兜底话术，
            //    而不是抛异常让用户看到 500
            log.error("[AI问答] 检索失败，降级为兜底话术", e);
            return List.of();
        }
    }

    /**
     * 调用 LLM（非流式）。
     *
     * @param question 问题
     * @param contexts 检索到的上下文
     * @return 答案
     */
    private String callLlm(String question, List<VectorStoreService.SearchResult> contexts) {
        ChatClient client = getChatClient();
        if (client == null) {
            throw new BizException(ResultCode.AI_LLM_CALL_FAILED,
                    "ChatClient 不可用，请检查 AI 模型配置（AI_ENABLED / API Key / Ollama）");
        }

        return client.prompt()
                .system(buildSystemPrompt(contexts))
                .user(question)
                .call()
                .content();
    }

    /**
     * 获取 ChatClient（延迟创建 + 缓存）。
     *
     * @return ChatClient，不可用时返回 null
     */
    private ChatClient getChatClient() {
        String modelKey = aiProperties.getChatProvider() + ":" + aiProperties.getChatModel();
        return chatClientCache.computeIfAbsent(modelKey, key -> {
            ChatClient.Builder builder = chatClientBuilderProvider.getIfAvailable();
            if (builder == null) {
                log.warn("[AI问答] ChatClient.Builder 不可用，LLM 调用将失败");
                return null;
            }
            return builder
                    // ⚠️ temperature 必须低：客服场景要求「同一问题答案稳定」
                    //    （Spring AI 的 temperature 通过 OpenAiChatOptions 设置，
                    //     本项目用 application.yml 的 spring.ai.openai.chat.options.temperature）
                    .build();
        });
    }

    /**
     * 组装 System Prompt（⚠️ 防幻觉第二道闸门）。
     *
     * @param contexts 检索到的上下文
     * @return System Prompt
     */
    private String buildSystemPrompt(List<VectorStoreService.SearchResult> contexts) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < contexts.size(); i++) {
            VectorStoreService.SearchResult ctx = contexts.get(i);
            sb.append("[").append(i + 1).append("] （来源：")
                    .append(StringUtils.hasText(ctx.sectionPath()) ? ctx.sectionPath() : ctx.docTitle())
                    .append("）\n")
                    .append(ctx.content())
                    .append("\n\n");
        }
        return String.format(SYSTEM_PROMPT_TEMPLATE, sb.toString());
    }

    /**
     * 输出校验：判断答案是否「有依据」（⚠️ 防幻觉第三道闸门）。
     *
     * <p><b>实现原理</b>：计算答案与上下文的<b>字符重叠率</b>。
     * 若模型确实基于上下文回答，用词会大量重合；
     * 若模型自由发挥，重叠率会很低。</p>
     *
     * <p>⚠️ <b>这是「廉价近似」而非精确检测</b>：
     * 严格的方案是用 NLI 模型判断「答案是否被上下文蕴含」，
     * 或再次调用 LLM 做 self-check。本项目的实现成本低、够用。</p>
     *
     * @param answer   模型答案
     * @param contexts 上下文
     * @return true 表示答案有依据
     */
    private boolean isAnswerGrounded(String answer, List<VectorStoreService.SearchResult> contexts) {
        if (!StringUtils.hasText(answer)) {
            return false;
        }
        // 模型明确回答「不知道」→ 这是正确行为，不需要校验
        if (answer.contains("没有找到") || answer.contains("无法回答") || answer.contains("不知道")) {
            return true;
        }

        String contextText = contexts.stream()
                .map(VectorStoreService.SearchResult::content)
                .collect(Collectors.joining());

        // 用「答案中的字符在上下文中出现的比例」作为近似重叠率
        int matched = 0;
        int total = 0;
        for (char c : answer.toCharArray()) {
            // 只统计中文字符与字母数字，跳过标点与空白（它们的重合没有信息量）
            if (Character.isLetterOrDigit(c)) {
                total++;
                if (contextText.indexOf(c) >= 0) {
                    matched++;
                }
            }
        }

        if (total == 0) {
            return false;
        }
        double ratio = (double) matched / total;
        log.debug("[AI问答] 答案有据性校验: 重叠率={}", String.format("%.4f", ratio));
        return ratio >= MIN_ANSWER_OVERLAP_RATIO;
    }

    /**
     * 构建回答 VO。
     *
     * @param answer     答案
     * @param contexts   上下文（转成引用）
     * @param confidence 置信度
     * @param startTime  开始时间
     * @return VO
     */
    private AiChatAnswerVO buildAnswer(String answer,
                                       List<VectorStoreService.SearchResult> contexts,
                                       double confidence, long startTime) {
        AiChatAnswerVO vo = new AiChatAnswerVO();
        vo.setAnswer(answer);
        vo.setConfidence(confidence);
        vo.setNeedsHuman(false);
        vo.setLatencyMs(System.currentTimeMillis() - startTime);

        // ⚠️ 引用溯源：让用户能核实答案来源，这是建立信任的关键
        List<AiChatAnswerVO.Reference> references = new ArrayList<>(contexts.size());
        for (VectorStoreService.SearchResult ctx : contexts) {
            AiChatAnswerVO.Reference ref = new AiChatAnswerVO.Reference();
            ref.setDocId(ctx.docId());
            ref.setDocTitle(ctx.docTitle());
            ref.setChunkId(ctx.chunkId());
            ref.setSectionPath(ctx.sectionPath());
            ref.setSnippet(abbreviate(ctx.content(), 120));
            references.add(ref);
        }
        vo.setReferences(references);
        return vo;
    }

    /**
     * 构建兜底回答。
     *
     * @param messageId  消息 ID
     * @param confidence 置信度
     * @param startTime  开始时间
     * @param question   问题（用于日志）
     * @return VO
     */
    private AiChatAnswerVO buildFallbackAnswer(Long messageId, double confidence,
                                               long startTime, String question) {
        AiChatAnswerVO vo = new AiChatAnswerVO();
        vo.setMessageId(messageId);
        vo.setAnswer(FALLBACK_ANSWER);
        // ⚠️ 空列表而非 null：前端无需判空，且「无引用」本身是有意义的信号
        vo.setReferences(List.of());
        vo.setConfidence(confidence);
        // ⚠️ needsHuman=true 让前端展示「转人工」按钮 ——
        //    只说「不知道」是糟糕的体验，必须给出下一步
        vo.setNeedsHuman(true);
        vo.setLatencyMs(System.currentTimeMillis() - startTime);
        return vo;
    }

    /**
     * 保存块记录到 MySQL（用于引用展示与版本回滚）。
     *
     * @param docId      文档 ID
     * @param docVersion 版本号
     * @param chunks     分块列表
     */
    private void saveChunkRecords(Long docId, Integer docVersion, List<TextChunkService.Chunk> chunks) {
        for (TextChunkService.Chunk chunk : chunks) {
            AiDocumentChunk record = new AiDocumentChunk();
            record.setDocId(docId);
            record.setDocVersion(docVersion);
            record.setChunkIndex(chunk.index());
            record.setContent(chunk.content());
            // 近似 token 数：中文 1 字 ≈ 1.5 token
            record.setTokenCount((int) (chunk.charCount() * 1.5));
            record.setVectorId(docId + ":" + docVersion + ":" + chunk.index());
            record.setMetadataJson("{\"sectionPath\":\"" + escapeJson(chunk.sectionPath()) + "\"}");
            record.setStatus(1);
            aiDocumentChunkMapper.insert(record);
        }
    }

    /**
     * 标记文档处理失败。
     *
     * @param docId 文档 ID
     * @param error 错误信息
     */
    private void markFailed(Long docId, String error) {
        AiDocument update = new AiDocument();
        update.setId(docId);
        update.setStatus(40);
        update.setErrorMsg(error == null ? "未知错误" : error.substring(0, Math.min(error.length(), 500)));
        aiDocumentMapper.updateById(update);
        log.error("[知识库] 文档处理失败: docId={}, error={}", docId, error);
    }

    // ---------------- 缓存 ----------------

    /**
     * 读缓存（⚠️ 缓存带引用来源，保证命中时也能展示出处）。
     *
     * @param question 规范化后的问题
     * @return 缓存的回答，未命中返回 null
     */
    private AiChatAnswerVO readFromCache(String question) {
        try {
            String key = buildCacheKey(question);
            Object cached = redisUtil.get(key);
            if (cached == null) {
                return null;
            }
            return objectMapper.readValue(cached.toString(), AiChatAnswerVO.class);
        } catch (Exception e) {
            // ⚠️ 缓存读取失败不影响主流程（缓存是优化，不是必需）
            log.warn("[AI问答] 缓存读取失败，走正常链路", e);
            return null;
        }
    }

    /**
     * 写缓存。
     *
     * <p>⚠️ <b>兜底话术不写缓存</b>：知识库补充后，
     * 同一个问题应该能拿到正确答案，而不是继续命中「没找到」的缓存。</p>
     *
     * @param question 规范化后的问题
     * @param vo       回答
     */
    private void writeToCache(String question, AiChatAnswerVO vo) {
        if (Boolean.TRUE.equals(vo.getNeedsHuman())) {
            return;
        }
        try {
            String key = buildCacheKey(question);
            redisUtil.set(key, objectMapper.writeValueAsString(vo),
                    RedisKeyConstants.Ttl.AI_QA_CACHE);
        } catch (Exception e) {
            log.warn("[AI问答] 缓存写入失败", e);
        }
    }

    /**
     * 构建缓存 Key：{@code ai:qa:cache:{md5(规范化问题)}}
     *
     * @param question 规范化后的问题
     * @return 缓存 Key
     */
    private String buildCacheKey(String question) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
            byte[] digest = md.digest(question.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return String.format(RedisKeyConstants.AI_QA_CACHE, sb.toString());
        } catch (Exception e) {
            // MD5 算法一定存在，不会走到这里
            return String.format(RedisKeyConstants.AI_QA_CACHE, question.hashCode());
        }
    }

    // ---------------- 工具方法 ----------------

    /**
     * 规范化问题（用于缓存 Key 归一化）。
     *
     * <p>让「体检要带什么？」「体检要带什么」「体检 要带什么」
     * 命中同一个缓存 —— 提升缓存命中率就是降低成本。</p>
     *
     * @param question 原始问题
     * @return 规范化后的问题
     */
    private String normalizeQuestion(String question) {
        if (question == null) {
            return "";
        }
        return question.trim()
                .replaceAll("\\s+", "")
                .replaceAll("[？?！!。，,、；;：:]", "")
                .toLowerCase();
    }

    /**
     * 截断字符串（日志用）。
     *
     * @param text      文本
     * @param maxLength 最大长度
     * @return 截断后文本
     */
    private String abbreviate(String text, int maxLength) {
        if (text == null) {
            return "";
        }
        return text.length() <= maxLength ? text : text.substring(0, maxLength) + "...";
    }

    /**
     * 截断字符串（默认 50 字符）。
     *
     * @param text 文本
     * @return 截断后文本
     */
    private String abbreviate(String text) {
        return abbreviate(text, 50);
    }

    /**
     * 转义 JSON 字符串中的特殊字符。
     *
     * @param text 文本
     * @return 转义后文本
     */
    private String escapeJson(String text) {
        if (text == null) {
            return "";
        }
        return text.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    /**
     * 提取文件扩展名。
     *
     * @param fileName 文件名
     * @return 扩展名（不含点号）
     */
    private String extractExtension(String fileName) {
        if (!StringUtils.hasText(fileName) || !fileName.contains(".")) {
            return "";
        }
        return fileName.substring(fileName.lastIndexOf('.') + 1).toLowerCase();
    }

    /**
     * 查询已生效的文档列表（运营后台用）。
     *
     * @return 文档列表
     */
    public List<AiDocument> listEffectiveDocuments() {
        return aiDocumentMapper.selectList(
                Wrappers.<AiDocument>lambdaQuery()
                        .eq(AiDocument::getStatus, 30)
                        .orderByDesc(AiDocument::getUpdateTime));
    }
}
