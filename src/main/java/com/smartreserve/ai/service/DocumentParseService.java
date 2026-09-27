package com.smartreserve.ai.service;

import java.io.InputStream;

/**
 * 文档解析服务
 *
 * <p><b>【在业务链路中的位置和作用】</b></p>
 * <pre>
 *   MQ 消费者收到「文档向量化」消息
 *     ↓
 *   【本服务】从对象存储读取文件 → Tika 抽取纯文本
 *     ↓
 *   TextChunkService 语义切分 → EmbeddingService 向量化 → VectorStoreService 入库
 * </pre>
 *
 * <p><b>【涉及的技术原理】</b></p>
 * <ol>
 *   <li><b>Apache Tika 的「格式无关文本抽取」原理</b>：
 *       <pre>
 *   Tika 内部用「检测 → 委托」两步：
 *     ① Detector 判断文件真实类型（优先看【魔数】，其次扩展名、MIME）
 *     ② 从 Parser 注册表里找到对应解析器，委托它抽取文本
 *         PDF  → PDFBox
 *         DOCX → POI（OOXML）
 *         HTML → 自带 HtmlParser
 *         ...
 *   → 业务代码只需 `tika.parseToString(inputStream)`，无需 if-else

 *   ⚠️ 关键前提：**文件必须有文字层**
 *     扫描件 PDF（本质是图片）抽不出任何文本 ——
 *     需要先做 OCR（Tesseract），这是完全不同的技术栈
 *       </pre></li>
 *
 *   <li><b>⚠️ 为什么抽取后必须「清洗」</b>：
 *       <pre>
 *   PDF 抽取出的原始文本通常包含大量噪音：
 *     · 页眉页脚（每页重复出现，会污染向量检索）
 *     · 连字符断词（"预约\n须知" 被拆成两行）
 *     · 全角/半角混用、多个连续空格、零宽字符
 *     · 中文之间的多余换行（PDF 按坐标换行，不是按语义）
 *   → 不清洗会让「同一个语义」在向量空间里被切得很散，检索质量骤降
 *       </pre>
 *       <b>清洗是 RAG 效果最容易被低估、但收益很高的一步。</b></li>
 * </ol>
 *
 * <p><b>【业务边界处理】</b></p>
 * <table border="1">
 *   <tr><th>边界场景</th><th>处理方式</th></tr>
 *   <tr><td>加密 PDF（有密码）</td>
 *       <td>Tika 抛 {@code EncryptedDocumentException} →
 *           捕获后返回「文档已加密，请上传未加密版本」，<b>不阻塞其他文档</b></td></tr>
 *   <tr><td>扫描件（无文字层）</td>
 *       <td>抽取结果为空或极短 → 判定为「疑似扫描件」，
 *           提示「文档无可提取文字，如需支持请先做 OCR」</td></tr>
 *   <tr><td>超大文档（1000 页）</td>
 *       <td>⚠️ 全量抽取会占用大量内存与时间。
 *           设置<b>文本长度上限</b>（本项目 500KB 字符），超出部分截断并告警 ——
 *           知识库不需要整本书，只需核心内容</td></tr>
 *   <tr><td>格式不支持</td>
 *       <td>Tika 抛异常 → 返回「不支持的文件格式」，
 *           并在错误信息里列出支持的格式，便于运营自助解决</td></tr>
 *   <tr><td>文件损坏</td>
 *       <td>抽取抛异常 → 标记文档 status=40 失败并记录 errorMsg，
 *           <b>不重试</b>（损坏的文件重试多少次都一样）</td></tr>
 * </table>
 *
 * <p><b>【并发扩大 10 倍会先出什么问题】</b></p>
 * <ol>
 *   <li><b>最先出问题：Tika 的内存占用</b>。
 *       解析大 PDF 时 PDFBox 会把页面内容载入内存，
 *       一个 100MB 的 PDF 可能占用数百 MB 堆内存。
 *       并发解析扩大 10 倍后，<b>很容易 OOM</b>。
 *       <b>应对</b>：① 严格限制并发解析数（本项目消费者并发 2~5）；
 *       ② 限制单文件大小（50MB）；
 *       ③ 大文件走独立的解析服务（可单独扩容 + 独立 JVM 堆）。</li>
 *   <li><b>其次是解析耗时导致消息积压</b>。
 *       解析 1000 页 PDF 可能耗时 30 秒以上，
 *       远超 MQ 消费者的默认超时。消息会积压，文档长时间处于「解析中」。
 *       <b>应对</b>：① 把「解析」与「向量化」拆成两个独立队列，
 *       避免慢任务阻塞快任务；② 用 Virtual Threads 提升 IO 等待期的吞吐（见实现）。</li>
 *   <li><b>再次是 Tika 的线程安全</b>。
 *       ⚠️ {@code Tika} 实例是<b>线程安全</b>的（可复用），
 *       但 {@code Parser} 的某些实现<b>不是</b>。
 *       <b>应对</b>：复用 {@code Tika} 单例，不要缓存 {@code Parser} 实例。</li>
 * </ol>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
public interface DocumentParseService {

    /**
     * 解析文档，抽取纯文本。
     *
     * @param inputStream 文件流（调用方负责关闭）
     * @param fileName    文件名（用于 Tika 辅助判断类型）
     * @return 清洗后的纯文本
     */
    String parseToText(InputStream inputStream, String fileName);

    /**
     * 解析并返回统计信息（用于运营排查「为什么这个文档切出 0 个块」）。
     *
     * @param inputStream 文件流
     * @param fileName    文件名
     * @return 解析结果（含原始长度、清洗后长度、是否疑似扫描件）
     */
    ParseResult parseWithStats(InputStream inputStream, String fileName);

    /**
     * 解析结果。
     *
     * @param text            清洗后的文本
     * @param rawLength       原始文本长度
     * @param cleanedLength   清洗后长度
     * @param suspectedScan   是否疑似扫描件（无文字层）
     * @param truncated       是否因超长被截断
     */
    record ParseResult(String text, int rawLength, int cleanedLength,
                       boolean suspectedScan, boolean truncated) {
    }
}
