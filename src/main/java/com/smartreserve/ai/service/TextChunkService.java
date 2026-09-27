package com.smartreserve.ai.service;

import java.util.List;

/**
 * 文本分块服务（Chunking）
 *
 * <p><b>【在业务链路中的位置和作用】</b></p>
 * <pre>
 *   文档解析（Tika 抽取 + 清洗）
 *     ↓
 *   【本服务】语义切分 ← RAG 效果的第一道分水岭
 *     ↓
 *   Embedding 向量化 → 写入向量库
 * </pre>
 * <p><b>为什么分块质量决定 RAG 上限</b>：
 * 检索的最小单位是「块」，不是「文档」。
 * 若块切得不好（如把「体检要带身份证」和「体检要空腹」切在同一个块里），
 * 检索「要带什么」时会把「要空腹」也召回来，<b>噪音直接进入 Prompt</b>。
 * 后续的 Rerank、Prompt 优化都救不回来 —— <b>垃圾进，垃圾出。</b></p>
 *
 * <p><b>【涉及的技术原理】</b></p>
 * <ol>
 *   <li><b>三种分块策略的对比</b>：
 *       <table border="1">
 *         <tr><th>策略</th><th>做法</th><th>优点</th><th>缺点</th></tr>
 *         <tr><td>固定长度</td><td>每 N 个字符切一刀</td>
 *             <td>简单、块大小均匀</td>
 *             <td>❌ 会把句子/段落切在中间，语义破碎</td></tr>
 *         <tr><td><b>语义切分（本项目）</b></td>
 *             <td>按「标题 → 段落 → 句子」的优先级递归切分</td>
 *             <td>✅ 保持语义完整，同块内容主题一致</td>
 *             <td>块大小不均匀</td></tr>
 *         <tr><td>父子块</td><td>检索用小块，返回给 LLM 时用其父块</td>
 *             <td>✅ 兼顾检索精度与上下文完整</td>
 *             <td>实现复杂，需额外存储父子关系</td></tr>
 *       </table>
 *       <b>本项目采用「语义切分 + 固定长度兜底」</b>：
 *       先按 Markdown 标题/空行切出语义段，若某段仍超长再按句号滑窗切分。</li>
 *
 *   <li><b>⚠️ chunkSize 怎么选（可调参数）</b>：
 *       <table border="1">
 *         <tr><th>取值</th><th>效果</th><th>适用场景</th></tr>
 *         <tr><td>太小（&lt; 200 token）</td>
 *             <td>❌ 块内信息不完整（一句话被拆开），
 *                 且块数量暴增 → 向量库膨胀 + 检索噪音多</td>
 *             <td>只适合「FAQ 一句话一条」的场景</td></tr>
 *         <tr><td><b>512 token（本项目默认）</b></td>
 *             <td>✅ 约等于中文 300~400 字，能容纳一个完整小节</td>
 *             <td>通用知识库（产品手册、政策文件）</td></tr>
 *         <tr><td>太大（&gt; 1500 token）</td>
 *             <td>❌ 一个块里混多个主题，
 *                 向量是「多主题的平均」→ 检索时哪个主题都匹配不准；
 *                 且送入 Prompt 时占用大量 token</td>
 *             <td>只适合「需要长上下文推理」的场景</td></tr>
 *       </table>
 *       <b>经验值</b>：中文场景 300~600 token 是甜点区。
 *       本项目用「字符数」近似（中文 1 字 ≈ 1.5 token），
 *       默认 512 字符 ≈ 340 token。</li>
 *
 *   <li><b>⚠️ overlap 为什么必须有（以及怎么选）</b>：
 *       <pre>
 *   不重叠的反例：
 *     块1: "...体检当天需携带身份证、医保卡。请提前 30 分钟到达，"
 *     块2: "迟到超过 15 分钟视为放弃。空腹要求：前一晚 10 点后禁食..."
 *   用户问「体检要提前多久到」→ 命中块1，但「30 分钟」恰好在块1末尾，
 *   语义被截断，LLM 看到的是不完整的句子 → 可能答错

 *   加 overlap（本项目 128 字符）后：
 *     块1: "...需携带身份证、医保卡。请提前 30 分钟到达，迟到超过 15 分钟视为放弃。"
 *     块2: "请提前 30 分钟到达，迟到超过 15 分钟视为放弃。空腹要求：..."
 *   → 关键信息在【至少一个块中完整出现】

 *   代价：存储与向量化量增加 overlap/chunkSize ≈ 25%
 *   ⚠️ 经验值：overlap = chunkSize 的 10%~25%。
 *      过小（&lt;10%）起不到防截断作用；过大（&gt;30%）会让块之间高度相似，
 *      检索时召回多个几乎相同的块，浪费 Prompt token
 *       </pre></li>
 * </ol>
 *
 * <p><b>【业务边界处理】</b></p>
 * <table border="1">
 *   <tr><th>边界场景</th><th>处理方式</th></tr>
 *   <tr><td>文本为空（扫描件）</td>
 *       <td>返回空列表，由调用方判定为解析失败，<b>不产生 0 长度的块</b></td></tr>
 *   <tr><td>文本极短（少于 chunkSize）</td>
 *       <td>整篇作为 1 个块返回，不做无意义切分</td></tr>
 *   <tr><td>overlap ≥ chunkSize</td>
 *       <td>⚠️ <b>会导致死循环</b>（每次只前进负数或零个字符）。
 *           启动时校验参数并在切分前兜底修正</td></tr>
 *   <tr><td>单个「语义段」超长（如无标点的长表格）</td>
 *       <td>按句号滑窗二次切分；若无句号则强制按长度切</td></tr>
 *   <tr><td>切出大量过短的块（&lt; 50 字符）</td>
 *       <td>与相邻块合并 —— 过短的块向量信息量不足，检索时容易误命中</td></tr>
 * </table>
 *
 * <p><b>【并发扩大 10 倍会先出什么问题】</b></p>
 * <ol>
 *   <li><b>最先出问题：块数量爆炸导致向量库膨胀</b>。
 *       若 chunkSize 设得过小，一份 100 页的文档可能切出 2000 个块。
 *       文档量扩大 10 倍后，向量库的存储与索引构建时间都线性增长。
 *       <b>应对</b>：① 合理设置 chunkSize（不要为了「检索精准」而盲目调小）；
 *       ② 定期清理不再使用的文档版本（本项目用 doc_version 管理）。</li>
 *   <li><b>其次是 Embedding 的调用量</b>。
 *       每个块一次 Embedding 调用。块数量扩大 10 倍后，
 *       API 调用成本与限流风险同步放大。
 *       <b>应对</b>：① 批量调用（多数 Embedding API 支持一次传多个文本）；
 *       ② <b>用 Virtual Threads 并发调用</b>（见 DocumentEmbeddingConsumer）；
 *       ③ 对相同内容做去重（同一份文档被重复上传时不重复向量化）。</li>
 *   <li><b>再次是分块本身的内存占用</b>。
 *       切分需要把整个文档文本载入内存。
 *       大文档并发处理会 OOM。
 *       <b>应对</b>：限制单文档文本长度（本项目 500KB 字符）+ 限制并发数。</li>
 * </ol>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
public interface TextChunkService {

    /**
     * 把文本切分为语义块。
     *
     * @param text      清洗后的纯文本
     * @param docTitle  文档标题（写入块的元数据，用于引用展示）
     * @return 分块结果列表
     */
    List<Chunk> chunk(String text, String docTitle);

    /**
     * 文本块。
     *
     * @param index       块序号（从 0 开始）
     * @param content     块内容
     * @param charCount   字符数（近似 token 数 = 字符数 × 1.5）
     * @param sectionPath 章节路径（如「第二章 &gt; 到场要求」），用于引用展示
     */
    record Chunk(int index, String content, int charCount, String sectionPath) {
    }
}
