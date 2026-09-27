package com.smartreserve.ai.service;

import com.smartreserve.ai.dto.AiChatRequestDTO;
import com.smartreserve.ai.vo.AiChatAnswerVO;
import reactor.core.publisher.Flux;

/**
 * AI 客服服务（RAG 问答）
 *
 * <p><b>【在业务链路中的位置和作用】</b></p>
 * <pre>
 *   【离线：知识入库】
 *     上传 → 存对象存储 → 落库(status=0) → 发 MQ
 *       ↓ 消费者
 *     Tika 解析 → 清洗 → 语义切分 → Embedding → 写向量库 → 切版本(status=30)
 *
 *   【在线：用户提问】
 *     用户问题
 *       ↓ ① Redis 缓存查询（热门问题直接返回，省掉全部后续步骤）
 *       ↓ ② 向量化 → Top-K 召回（K=8）
 *       ↓ ③ Rerank 精排 → Top-N（N=3）
 *       ↓ ④ 置信度门控 ← ⚠️ 防幻觉第一道闸门
 *       ↓ ⑤ Prompt 组装（System 约束 + 上下文 + 问题）
 *       ↓ ⑥ LLM 生成（流式）
 *       ↓ ⑦ 输出校验 ← ⚠️ 防幻觉第三道闸门
 *       ↓ ⑧ 落库 + 写缓存
 * </pre>
 *
 * <p><b>【防幻觉的三道闸门（本模块最重要的设计）】</b></p>
 * <table border="1">
 *   <tr><th>#</th><th>闸门</th><th>做法</th><th>拦截什么</th></tr>
 *   <tr><td>①</td><td><b>置信度阈值</b></td>
 *       <td>Top1 相似度 &lt; {@code score-threshold}（默认 0.6）→
 *           <b>直接返回兜底话术，不调用 LLM</b></td>
 *       <td>「知识库里根本没这个内容」时的编造</td></tr>
 *   <tr><td>②</td><td><b>Prompt 硬约束</b></td>
 *       <td>System Prompt 明确三条：
 *           ① 只依据「参考资料」回答；
 *           ② 资料中没有的信息必须回答「不知道」；
 *           ③ 回答末尾标注引用编号</td>
 *       <td>「有相关资料但模型跑偏」时的自由发挥</td></tr>
 *   <tr><td>③</td><td><b>输出后校验</b></td>
 *       <td>计算「答案」与「上下文」的字符重叠度，
 *           低于阈值则替换为兜底话术</td>
 *       <td>「模型无视约束强行编造」的兜底</td></tr>
 * </table>
 * <p><b>为什么必须三道</b>：客服场景下<b>错误答案比没有答案更糟</b>——
 * 用户按错误指引白跑一趟会投诉，甚至引发法律风险。
 * 宁可多转几次人工，也不能给错答案。</p>
 *
 * <p><b>【如何评估检索质量（用户关注点）】</b></p>
 * <table border="1">
 *   <tr><th>指标</th><th>定义</th><th>怎么测</th><th>优化手段</th></tr>
 *   <tr><td><b>召回率 Recall@K</b></td>
 *       <td>Top-K 中是否包含「标准答案块」的比例</td>
 *       <td>构造 N 个「问题 → 应命中块」的标注集，
 *           统计 Top-K 命中率</td>
 *       <td>① 调大 K；② 混合检索（向量 + BM25）；
 *           ③ 优化分块（chunkSize/overlap）</td></tr>
 *   <tr><td><b>精确率 Precision@K</b></td>
 *       <td>Top-K 中有多少是真正相关的</td>
 *       <td>人工标注 Top-K 的相关性</td>
 *       <td>① <b>Rerank 重排序</b>（本项目预留）；
 *           ② 提高相似度阈值</td></tr>
 *   <tr><td><b>MRR（平均倒数排名）</b></td>
 *       <td>1 / 第一个正确结果的排名</td>
 *       <td>标注集统计</td>
 *       <td>Rerank 能显著提升 MRR</td></tr>
 *   <tr><td><b>端到端解决率</b></td>
 *       <td>未转人工的比例</td>
 *       <td>线上统计（本项目 {@code t_ai_chat_message.feedback}）</td>
 *       <td>补知识库、优化 Prompt</td></tr>
 * </table>
 * <p><b>⚠️ 没有标注集就无法优化</b>。建议先人工构造 30~50 条
 * 「问题 → 应命中块」的样本，作为回归测试集 ——
 * 每次调整分块/检索参数都跑一遍，用数据说话而不是凭感觉。</p>
 *
 * <p><b>【Rerank 重排序的优化原理】</b></p>
 * <pre>
 *   向量检索（Bi-Encoder）：问题和文档【分别】编码成向量，算距离
 *     ✅ 快（文档向量可预计算）
 *     ❌ 精度有限 —— 问题和文档没有交互，细节信息丢失

 *   Rerank（Cross-Encoder）：把「问题 + 候选文档」【拼在一起】送进模型打分
 *     ✅ 精度显著更高（能捕捉细粒度的语义交互）
 *     ❌ 慢（每个候选都要跑一次模型，无法预计算）

 *   → 所以两阶段配合：
 *     第一阶段用向量检索快速从 10 万块中筛出 8 个候选（快、粗）
 *     第二阶段用 Rerank 对 8 个候选精排（慢、准，但只 8 次调用）
 *     最终取 Top-3 送入 Prompt
 * </pre>
 *
 * <p><b>【业务边界处理】</b></p>
 * <table border="1">
 *   <tr><th>场景</th><th>处理</th></tr>
 *   <tr><td>知识库为空</td><td>直接走兜底话术 + 转人工，<b>不调用 LLM</b>（省钱且避免编造）</td></tr>
 *   <tr><td>向量库不可用</td><td>返回空结果 → 兜底话术（<b>fail-safe</b>）</td></tr>
 *   <tr><td>LLM 调用失败/超时</td><td>捕获异常 → 返回兜底话术 + 转人工，<b>不让用户看到 500</b></td></tr>
 *   <tr><td>AI 模块未启用</td><td>前置校验抛业务异常，提示「功能未启用」</td></tr>
 *   <tr><td>相同问题重复提问</td><td>Redis 缓存命中，<b>直接返回（含引用）</b>，
 *           省掉向量化 + 检索 + LLM 三段开销</td></tr>
 * </table>
 *
 * <p><b>【并发扩大 10 倍会先出什么问题】</b></p>
 * <ol>
 *   <li><b>最先出问题：LLM 的调用成本与限流</b>。
 *       每次问答都要调一次 LLM（几千 token）。
 *       并发扩大 10 倍后，<b>费用与限流会先触发</b>。
 *       <b>应对</b>：① <b>缓存是最高性价比的手段</b>（本项目已做）；
 *       ② 限制单用户每日提问次数；③ 用更小/更便宜的模型。</li>
 *   <li><b>其次是 SSE 连接占用的线程</b>。
 *       流式返回时，每个请求要维持一个长连接（可能持续 10 秒以上）。
 *       传统「一请求一线程」模型下，1 万并发需要 1 万线程。
 *       <b>应对</b>：① 用 Servlet 的异步返回（{@code SseEmitter}）释放容器线程；
 *       ② <b>或启用 Virtual Threads</b>（JDK 21），
 *       让 1 万并发只需要几百个载体线程（见 application.yml 的
 *       {@code spring.threads.virtual.enabled}）。</li>
 *   <li><b>再次是向量检索的延迟长尾</b>。
 *       高并发下 HNSW 的查询延迟 P99 会明显上升。
 *       <b>应对</b>：缓存 + 限制 ef_search + 独立部署向量库。</li>
 * </ol>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
public interface AiChatService {

    /**
     * 用户提问（非流式）。
     *
     * @param userId 用户 ID（可为 null 表示游客）
     * @param dto    提问参数
     * @return 回答（含引用出处）
     */
    AiChatAnswerVO ask(Long userId, AiChatRequestDTO dto);

    /**
     * 用户提问（流式，SSE）。
     *
     * @param userId 用户 ID
     * @param dto    提问参数
     * @return 流式回答片段
     */
    Flux<String> askStream(Long userId, AiChatRequestDTO dto);

    /**
     * 上传知识文档（存对象存储 + 落库 + 发 MQ 异步向量化）。
     *
     * @param title     文档标题
     * @param fileName  原始文件名
     * @param contentType 内容类型
     * @param content   文件字节
     * @param opsUserId 上传人
     * @return 文档 ID
     */
    Long uploadDocument(String title, String fileName, String contentType,
                        byte[] content, Long opsUserId);

    /**
     * 异步处理文档向量化（由 MQ 消费者调用）。
     *
     * @param docId 文档 ID
     */
    void processDocumentEmbedding(Long docId);

    /**
     * 重建文档向量（版本切换）。
     *
     * @param docId 文档 ID
     */
    void rebuildDocumentVector(Long docId);

    /**
     * 提交回答反馈。
     *
     * @param userId    用户 ID
     * @param messageId 消息 ID
     * @param useful    是否有用
     */
    void submitFeedback(Long userId, Long messageId, boolean useful);
}
