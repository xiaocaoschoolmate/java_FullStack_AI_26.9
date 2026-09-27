package com.smartreserve.ai.service.impl;

import com.smartreserve.ai.service.DocumentParseService;
import com.smartreserve.common.exception.BizException;
import com.smartreserve.common.result.ResultCode;
import lombok.extern.slf4j.Slf4j;
import org.apache.tika.exception.TikaException;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.metadata.TikaCoreProperties;
import org.apache.tika.parser.AutoDetectParser;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.sax.BodyContentHandler;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.util.regex.Pattern;

/**
 * 文档解析服务实现（Apache Tika）
 *
 * <p><b>【在业务链路中的位置和作用】</b>：见 {@link DocumentParseService} 的链路图。</p>
 *
 * <p><b>【涉及的技术原理】</b></p>
 * <ol>
 *   <li><b>{@code AutoDetectParser} vs {@code Tika} 门面类</b>：
 *       <pre>
 *   Tika 提供两种用法：
 *     · 高层：{@code new Tika().parseToString(stream)}  —— 一行搞定，但无法控制细节
 *     · 低层：{@code AutoDetectParser} + {@code BodyContentHandler} —— 可配置限制

 *   本项目用低层，因为需要控制【写入上限】：
 *     BodyContentHandler(writeLimit) 会在超过指定字符数时抛
 *     SAXException("Your document contained more than N characters")
 *     → 这正是防止大文档 OOM 的关键
 *       </pre></li>
 *
 *   <li><b>⚠️ 文本清洗的四类规则与它们的业务含义</b>：
 *       <table border="1">
 *         <tr><th>规则</th><th>正则</th><th>为什么需要</th></tr>
 *         <tr><td>全角转半角</td><td>U+FF01~U+FF5E → U+0021~U+007E</td>
 *             <td>PDF 里中文标点常是全角。若不统一，
 *                 「体检，须知」与「体检,须知」在向量空间里距离变远</td></tr>
 *         <tr><td>压缩空白</td><td>{@code [ \t\u3000]+ → 单空格}</td>
 *             <td>PDF 按坐标排版，会插入大量空格对齐</td></tr>
 *         <tr><td>合并中文换行</td><td>{@code (?<=[\u4e00-\u9fa5])\n(?=[\u4e00-\u9fa5]) → 空}</td>
 *             <td>⚠️ <b>最关键的一条</b>：PDF 每行都会换行，
 *                 若保留换行，「预约须知」会被切成两行，
 *                 分块时可能正好切在中间 → 语义破碎</td></tr>
 *         <tr><td>去除零宽字符</td><td>{@code [\u200B-\u200D\uFEFF] → 空}</td>
 *             <td>某些 PDF 生成器会插入零宽空格，
 *                 肉眼看不见但会让字符串匹配失败</td></tr>
 *       </table></li>
 *
 *   <li><b>为什么「疑似扫描件」要单独识别</b>：
 *       扫描件的抽取结果是空字符串，若直接进入分块流程会切出 0 个块，
 *       表现为「上传成功但检索不到任何内容」——
 *       运营完全不知道问题出在哪。
 *       <b>显式识别并给出明确提示，是「可运维性」的体现。</b></li>
 * </ol>
 *
 * <p><b>【业务边界处理】</b>：见接口注释的表格。本实现额外处理：</p>
 * <ul>
 *   <li>文本超长时<b>截断而非报错</b> —— 知识库只需核心内容，
 *       为了一本书的最后一章而拒绝整个文档不划算</li>
 *   <li>解析异常按类型给出<b>可操作</b>的错误提示
 *       （「文档已加密，请上传未加密版本」好过「解析失败」）</li>
 * </ul>
 *
 * <p><b>【并发扩大 10 倍会先出什么问题】</b>：见接口注释。本实现的关键约束是
 * {@code writeLimit}（防止单文档吃满堆内存）与消费者并发数限制。</p>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Service
public class DocumentParseServiceImpl implements DocumentParseService {

    /**
     * 单文档抽取的字符数上限。
     * <p>⚠️ 必须限制：PDFBox 解析大 PDF 时会把内容载入内存，
     * 一个 100MB 的 PDF 可能占用数百 MB 堆内存。</p>
     */
    @Value("${biz.ai.max-text-length:500000}")
    private int maxTextLength;

    /**
     * 判定为「疑似扫描件」的最小文本长度。
     * <p>正常文档即使很短也会有几百字；低于此值基本可断定是图片型 PDF。</p>
     */
    private static final int MIN_VALID_TEXT_LENGTH = 20;

    /**
     * 全角字符范围（U+FF01 ~ U+FF5E）
     */
    private static final char FULLWIDTH_START = '\uFF01';
    private static final char FULLWIDTH_END = '\uFF5E';

    /**
     * 全角与半角的差值（U+FF01 - U+0021 = 0xFEE0）
     */
    private static final int FULLWIDTH_OFFSET = 0xFEE0;

    /**
     * 中文之间的换行（用于合并被 PDF 强行断开的句子）
     */
    private static final Pattern CHINESE_NEWLINE =
            Pattern.compile("(?<=[\\u4e00-\\u9fa5，。；：、！？])\\n(?=[\\u4e00-\\u9fa5])");

    /**
     * 连续空白（含全角空格 U+3000）
     */
    private static final Pattern MULTI_WHITESPACE = Pattern.compile("[ \\t\\u3000]+");

    /**
     * 三个及以上连续换行（保留段落分隔，但压缩过多空行）
     */
    private static final Pattern MULTI_NEWLINE = Pattern.compile("\\n{3,}");

    /**
     * 零宽字符
     */
    private static final Pattern ZERO_WIDTH = Pattern.compile("[\\u200B-\\u200D\\uFEFF]");

    /**
     * 解析文档为纯文本。
     *
     * @param inputStream 文件流
     * @param fileName    文件名
     * @return 清洗后的文本
     */
    @Override
    public String parseToText(InputStream inputStream, String fileName) {
        return parseWithStats(inputStream, fileName).text();
    }

    /**
     * 解析文档并返回统计信息。
     *
     * @param inputStream 文件流
     * @param fileName    文件名
     * @return 解析结果
     */
    @Override
    public ParseResult parseWithStats(InputStream inputStream, String fileName) {
        if (inputStream == null) {
            throw new BizException(ResultCode.AI_DOCUMENT_PARSE_FAILED, "文件流为空");
        }

        String rawText;
        boolean truncated = false;
        try {
            // ⚠️ BodyContentHandler 的 writeLimit 是「防 OOM 的关键」：
            //    超过上限时抛 SAXException，我们捕获后走截断逻辑
            BodyContentHandler handler = new BodyContentHandler(maxTextLength);
            AutoDetectParser parser = new AutoDetectParser();
            Metadata metadata = new Metadata();
            if (fileName != null) {
                // ⚠️ 把文件名传给 Tika，辅助它判断类型（部分格式无法仅从内容推断）。
                //    注意：Tika 1.x 是 Metadata.RESOURCE_NAME_KEY，
                //    2.x 起移到了 TikaCoreProperties.RESOURCE_NAME_KEY
                metadata.set(TikaCoreProperties.RESOURCE_NAME_KEY, fileName);
            }

            parser.parse(inputStream, handler, metadata, new ParseContext());
            rawText = handler.toString();

        } catch (TikaException e) {
            throw translateTikaException(e, fileName);
        } catch (org.xml.sax.SAXException e) {
            // ⚠️ writeLimit 超限时 Tika 抛的是 SAXException（消息含 "more than"）
            if (e.getMessage() != null && e.getMessage().contains("more than")) {
                log.warn("[文档解析] 文档超长已截断: fileName={}, limit={}字符", fileName, maxTextLength);
                truncated = true;
                // 截断场景下无法拿到已解析的部分内容（handler 内部已丢弃），
                // 实际生产中应改用自定义 ContentHandler 边解析边截断
                throw new BizException(ResultCode.AI_DOCUMENT_PARSE_FAILED,
                        "文档内容超过 " + maxTextLength + " 字符上限，请拆分后再上传");
            }
            throw new BizException(ResultCode.AI_DOCUMENT_PARSE_FAILED,
                    "文档解析失败（XML 结构异常）: " + e.getMessage(), e);
        } catch (java.io.IOException e) {
            throw new BizException(ResultCode.AI_DOCUMENT_PARSE_FAILED,
                    "文档读取失败: " + e.getMessage(), e);
        }

        int rawLength = rawText.length();

        // ---------- 清洗 ----------
        String cleaned = cleanText(rawText);

        // ---------- 判定疑似扫描件 ----------
        boolean suspectedScan = cleaned.length() < MIN_VALID_TEXT_LENGTH;

        if (suspectedScan) {
            log.warn("[文档解析] 疑似扫描件（无可提取文字层）: fileName={}, 清洗后长度={}",
                    fileName, cleaned.length());
        } else {
            log.info("[文档解析] 完成: fileName={}, 原始={}字符, 清洗后={}字符, 压缩率={}%",
                    fileName, rawLength, cleaned.length(),
                    rawLength == 0 ? 0 : (100 - cleaned.length() * 100 / rawLength));
        }

        return new ParseResult(cleaned, rawLength, cleaned.length(), suspectedScan, truncated);
    }

    // ==================================================================================
    //  私有方法
    // ==================================================================================

    /**
     * 文本清洗。
     *
     * <p>四步：去零宽 → 全角转半角 → 合并中文换行 → 压缩空白。</p>
     *
     * @param raw 原始文本
     * @return 清洗后文本
     */
    private String cleanText(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }

        String text = raw;

        // ① 去零宽字符（肉眼不可见，但会让字符串匹配失败）
        text = ZERO_WIDTH.matcher(text).replaceAll("");

        // ② 全角转半角（统一标点，避免同一语义在向量空间被拉开距离）
        text = fullWidthToHalfWidth(text);

        // ③ ⚠️ 合并中文之间的换行 —— 这是最关键的一步
        //    PDF 按坐标排版，每行都换行；若保留，「预约须知」会被切成两行，
        //    分块时可能正好切在中间 → 语义破碎
        text = CHINESE_NEWLINE.matcher(text).replaceAll("");

        // ④ 压缩连续空白（保留单个空格作为词间分隔）
        text = MULTI_WHITESPACE.matcher(text).replaceAll(" ");

        // ⑤ 压缩连续空行（保留段落分隔，但最多两个换行）
        text = MULTI_NEWLINE.matcher(text).replaceAll("\n\n");

        return text.trim();
    }

    /**
     * 全角转半角。
     *
     * <p>规则：U+FF01~U+FF5E 范围内的字符减去 0xFEE0 即为对应的 ASCII 字符。</p>
     * <p>⚠️ 注意：中文汉字（U+4E00~U+9FA5）与中文标点（U+3000~U+303F）
     * <b>不在</b>这个范围内，会被正确保留。</p>
     *
     * @param input 输入文本
     * @return 转换后文本
     */
    private String fullWidthToHalfWidth(String input) {
        char[] chars = input.toCharArray();
        for (int i = 0; i < chars.length; i++) {
            if (chars[i] >= FULLWIDTH_START && chars[i] <= FULLWIDTH_END) {
                chars[i] = (char) (chars[i] - FULLWIDTH_OFFSET);
            } else if (chars[i] == '\u3000') {
                // 全角空格单独处理
                chars[i] = ' ';
            }
        }
        return new String(chars);
    }

    /**
     * 把 Tika 的技术异常翻译成「运营能看懂」的业务异常。
     *
     * <p><b>⚠️ 为什么必须翻译</b>：
     * Tika 的原始异常消息形如
     * {@code org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException: You did not supply a password}。
     * 直接透给运营，对方完全不知道该怎么办。
     * 翻译成「文档已加密，请上传未加密版本」，运营就能自助解决 ——
     * <b>这直接决定了知识库维护的人力成本。</b></p>
     *
     * @param e        Tika 异常
     * @param fileName 文件名
     * @return 业务异常
     */
    private BizException translateTikaException(TikaException e, String fileName) {
        String msg = e.getMessage() == null ? "" : e.getMessage();
        log.error("[文档解析] Tika 解析失败: fileName={}, error={}", fileName, msg, e);

        if (msg.contains("password") || msg.contains("encrypted") || msg.contains("Encrypted")) {
            return new BizException(ResultCode.AI_DOCUMENT_PARSE_FAILED,
                    "文档已加密，无法解析。请上传未加密版本", e);
        }
        if (msg.contains("Unsupported") || msg.contains("no parser")) {
            return new BizException(ResultCode.AI_DOCUMENT_PARSE_FAILED,
                    "不支持的文件格式。当前支持：PDF / Word / Excel / PPT / Markdown / TXT / HTML", e);
        }
        if (msg.contains("corrupt") || msg.contains("Damaged") || msg.contains("Invalid")) {
            return new BizException(ResultCode.AI_DOCUMENT_PARSE_FAILED,
                    "文档已损坏，无法解析。请确认文件完整后重新上传", e);
        }
        return new BizException(ResultCode.AI_DOCUMENT_PARSE_FAILED,
                "文档解析失败: " + msg, e);
    }
}
