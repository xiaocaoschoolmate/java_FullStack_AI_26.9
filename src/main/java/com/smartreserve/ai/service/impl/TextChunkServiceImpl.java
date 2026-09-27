package com.smartreserve.ai.service.impl;

import com.smartreserve.ai.service.TextChunkService;
import com.smartreserve.config.properties.AiProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 文本分块服务实现（语义切分 + 滑窗兜底）
 *
 * <p><b>【在业务链路中的位置和作用】</b>：见 {@link TextChunkService} 的说明。</p>
 *
 * <p><b>【涉及的技术原理】</b></p>
 * <ol>
 *   <li><b>两阶段切分策略</b>：
 *       <pre>
 *   阶段一：按【语义边界】切出段落
 *     · Markdown 标题（# / ## / ###）→ 天然的主题边界
 *     · 连续空行 → 段落边界
 *     · 这一步保证「同一块内主题一致」

 *   阶段二：段落仍超长时，按【句子边界】滑窗切分
 *     · 按 。！？ 等句末标点切句
 *     · 累积句子直到接近 chunkSize，超出则成块
 *     · 保留 overlap 个字符的重叠（从上一个块的尾部复制）

 *   ⚠️ 为什么不在句子中间硬切：
 *      「体检当天需携带身份证、医保卡」被切成
 *      「体检当天需携带身份」+「证、医保卡」
 *      → 两个块的向量都表达不了完整语义，检索必然失败
 *       </pre></li>
 *
 *   <li><b>⚠️ overlap 的实现细节（最容易写错的地方）</b>：
 *       <pre>
 *   朴素做法（有 bug）：
 *     for (int i = 0; i &lt; text.length(); i += chunkSize - overlap) {
 *         chunk = text.substring(i, min(i + chunkSize, len));
 *     }
 *     → 会从【任意位置】开始，可能切在句子中间

 *   本项目的做法：
 *     按句子累积成块，成块后【回退 overlap 个字符】作为下一块的起点，
 *     且回退后必须对齐到句子边界（找到回退位置之后的第一个句末标点）
 *     → 既保证重叠，又保证每个块都以完整句子开头
 *       </pre></li>
 *
 *   <li><b>章节路径的提取（用于引用溯源）</b>：
 *       分块时记录「当前处于哪个标题下」，写入块的 metadata。
 *       检索到该块时，前端可以展示「来源：《体检须知》&gt; 第二章 &gt; 到场要求」——
 *       <b>这比只显示文档名有用得多</b>，用户能直接定位到原文位置。</li>
 * </ol>
 *
 * <p><b>【业务边界处理】</b>：见接口注释。本实现的关键防护：</p>
 * <ul>
 *   <li><b>overlap ≥ chunkSize 会导致死循环</b> —— 切分前强制校验并修正</li>
 *   <li><b>过短的块会被合并</b> —— 避免产生大量无意义的碎片块污染检索</li>
 * </ul>
 *
 * <p><b>【并发扩大 10 倍会先出什么问题】</b>：见接口注释。
 * 本实现是纯 CPU 计算（正则 + 字符串操作），无 IO，
 * 因此并发扩大时的主要压力在 <b>GC</b>（大量 substring 产生临时对象）。
 * 若成为瓶颈，可改用 {@code StringBuilder} 累积 + 偏移量引用原文（避免 substring 拷贝）。</p>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TextChunkServiceImpl implements TextChunkService {

    private final AiProperties aiProperties;

    /**
     * Markdown 标题行
     */
    private static final Pattern HEADING_PATTERN = Pattern.compile("^(#{1,6})\\s+(.+)$", Pattern.MULTILINE);

    /**
     * 句末标点（中英文）
     * <p>⚠️ 用「保留分隔符」的方式切分，否则句号会丢失，影响语义。</p>
     */
    private static final Pattern SENTENCE_END = Pattern.compile("(?<=[。！？；.!?;])");

    /**
     * 判定为「过短块」的阈值（字符数）。
     * <p>低于此值的块会与相邻块合并 —— 过短的块向量信息量不足，容易误命中。</p>
     */
    private static final int MIN_CHUNK_LENGTH = 50;

    /**
     * 把文本切分为语义块。
     *
     * @param text     清洗后的纯文本
     * @param docTitle 文档标题
     * @return 分块列表
     */
    @Override
    public List<Chunk> chunk(String text, String docTitle) {
        if (!StringUtils.hasText(text)) {
            // ⚠️ 返回空列表而非抛异常 —— 由调用方判定「疑似扫描件」
            return List.of();
        }

        // ---------- 参数校验与兜底 ----------
        int chunkSize = aiProperties.getChunkSize();
        int overlap = aiProperties.getChunkOverlap();

        // ⚠️ 关键防护：overlap 必须小于 chunkSize，否则切分时会「原地踏步」死循环
        if (overlap >= chunkSize) {
            int fixed = Math.max(1, chunkSize / 5);
            log.warn("[分块] overlap({}) >= chunkSize({})，会导致死循环，已自动修正为 {}",
                    overlap, chunkSize, fixed);
            overlap = fixed;
        }

        String normalized = text.trim();

        // 文本短于一个块 → 整篇作为 1 个块
        if (normalized.length() <= chunkSize) {
            return List.of(new Chunk(0, normalized, normalized.length(), docTitle));
        }

        // ---------- 阶段一：按语义边界（标题 + 空行）切出段落 ----------
        List<Segment> segments = splitBySemanticBoundary(normalized, docTitle);

        // ---------- 阶段二：段落超长则按句子滑窗切分 ----------
        List<Chunk> chunks = new ArrayList<>();
        int index = 0;
        for (Segment segment : segments) {
            if (segment.text().length() <= chunkSize) {
                // 段落本身不超长 → 直接成块
                if (StringUtils.hasText(segment.text())) {
                    chunks.add(new Chunk(index++, segment.text().trim(),
                            segment.text().trim().length(), segment.sectionPath()));
                }
            } else {
                // 段落超长 → 按句子滑窗切分
                List<String> subChunks = splitLongSegment(segment.text(), chunkSize, overlap);
                for (String sub : subChunks) {
                    if (StringUtils.hasText(sub)) {
                        chunks.add(new Chunk(index++, sub.trim(), sub.trim().length(), segment.sectionPath()));
                    }
                }
            }
        }

        // ---------- 后处理：合并过短的块 ----------
        List<Chunk> merged = mergeShortChunks(chunks, chunkSize);

        log.info("[分块] 完成: 文档={}, 原文={}字符, 切出={}个块, 平均块长={}字符",
                docTitle, normalized.length(), merged.size(),
                merged.isEmpty() ? 0 : normalized.length() / merged.size());

        return merged;
    }

    // ==================================================================================
    //  阶段一：语义边界切分
    // ==================================================================================

    /**
     * 按 Markdown 标题与空行切出语义段落。
     *
     * <p>同时记录每个段落所属的「章节路径」，用于引用溯源。</p>
     *
     * @param text     文本
     * @param docTitle 文档标题
     * @return 段落列表
     */
    private List<Segment> splitBySemanticBoundary(String text, String docTitle) {
        List<Segment> segments = new ArrayList<>();

        // 维护「当前章节路径」：遇到标题就更新
        // 用数组模拟栈（最多 6 级标题）
        String[] headingStack = new String[6];

        // 按空行切段（保留标题行本身作为段的一部分）
        String[] blocks = text.split("\\n\\s*\\n");
        for (String block : blocks) {
            if (!StringUtils.hasText(block)) {
                continue;
            }

            // 检查块内是否有标题，若有则更新章节路径
            Matcher matcher = HEADING_PATTERN.matcher(block);
            while (matcher.find()) {
                int level = matcher.group(1).length() - 1;  // # → 0, ## → 1
                if (level >= 0 && level < headingStack.length) {
                    headingStack[level] = matcher.group(2).trim();
                    // 清空更深层级的标题（新的二级标题意味着三级标题已失效）
                    for (int i = level + 1; i < headingStack.length; i++) {
                        headingStack[i] = null;
                    }
                }
            }

            segments.add(new Segment(block.trim(), buildSectionPath(headingStack, docTitle)));
        }

        return segments;
    }

    /**
     * 构建章节路径，如「体检须知 &gt; 第二章 &gt; 到场要求」。
     *
     * @param headingStack 标题栈
     * @param docTitle     文档标题
     * @return 章节路径
     */
    private String buildSectionPath(String[] headingStack, String docTitle) {
        StringBuilder sb = new StringBuilder();
        if (StringUtils.hasText(docTitle)) {
            sb.append(docTitle);
        }
        for (String heading : headingStack) {
            if (StringUtils.hasText(heading)) {
                if (sb.length() > 0) {
                    sb.append(" > ");
                }
                sb.append(heading);
            }
        }
        return sb.length() == 0 ? docTitle : sb.toString();
    }

    // ==================================================================================
    //  阶段二：句子滑窗切分
    // ==================================================================================

    /**
     * 把超长段落按句子边界滑窗切分，并保留 overlap 重叠。
     *
     * <p><b>⚠️ 实现要点</b>：成块后回退 {@code overlap} 个字符，
     * 且回退位置必须对齐到「句末标点之后」——
     * 否则块会以半句话开头，语义不完整。</p>
     *
     * @param segment   超长段落
     * @param chunkSize 块大小
     * @param overlap   重叠大小
     * @return 子块列表
     */
    private List<String> splitLongSegment(String segment, int chunkSize, int overlap) {
        // 先按句末标点切句（保留标点）
        String[] sentences = SENTENCE_END.split(segment);

        List<String> chunks = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        // 记录上一块尾部用于重叠的内容
        String carryOver = "";

        for (String sentence : sentences) {
            // 若加上这句会超长，且当前块已有内容 → 成块
            if (current.length() + sentence.length() > chunkSize && current.length() > 0) {
                String chunk = current.toString();
                chunks.add(chunk);

                // ⚠️ 回退 overlap：把上一块的尾部作为下一块的开头
                carryOver = tailOf(chunk, overlap);
                current = new StringBuilder(carryOver);
            }

            // 单句本身就超过 chunkSize（如无标点的长表格）→ 强制按长度切
            if (sentence.length() > chunkSize) {
                if (current.length() > 0) {
                    chunks.add(current.toString());
                    current = new StringBuilder();
                }
                // 按 chunkSize 硬切（此时无句边界可用，只能牺牲语义）
                for (int i = 0; i < sentence.length(); i += chunkSize - overlap) {
                    int end = Math.min(i + chunkSize, sentence.length());
                    chunks.add(sentence.substring(i, end));
                    if (end == sentence.length()) {
                        break;
                    }
                }
                continue;
            }

            current.append(sentence);
        }

        // 最后一块
        if (current.length() > 0) {
            chunks.add(current.toString());
        }

        return chunks;
    }

    /**
     * 取字符串尾部 N 个字符，并对齐到句子边界。
     *
     * <p>⚠️ 对齐的目的：让下一块以<b>完整句子</b>开头，而不是半句话。</p>
     *
     * @param text      原字符串
     * @param length    期望的尾部长度
     * @return 对齐后的尾部内容
     */
    private String tailOf(String text, int length) {
        if (text.length() <= length) {
            return text;
        }
        String tail = text.substring(text.length() - length);

        // 找到 tail 中第一个句末标点，从它之后开始（保证以完整句子开头）
        for (int i = 0; i < tail.length(); i++) {
            char c = tail.charAt(i);
            if (c == '。' || c == '！' || c == '？' || c == '；' || c == '.' || c == '!' || c == '?' || c == ';') {
                return tail.substring(i + 1);
            }
        }
        // 找不到句末标点（长句/表格）→ 只能用原始尾部
        return tail;
    }

    // ==================================================================================
    //  后处理：合并过短的块
    // ==================================================================================

    /**
     * 合并过短的块。
     *
     * <p><b>为什么必须合并</b>：过短的块（如「3. 其他事项」这种只有标题的行）
     * 向量信息量极低，检索时容易与任何问题都「看起来相似」，
     * 成为噪音源。<b>把短块并入相邻块，能显著降低误召回。</b></p>
     *
     * @param chunks    原始块列表
     * @param chunkSize 块大小上限
     * @return 合并后的块列表
     */
    private List<Chunk> mergeShortChunks(List<Chunk> chunks, int chunkSize) {
        if (chunks.size() <= 1) {
            return chunks;
        }

        List<Chunk> result = new ArrayList<>();
        StringBuilder buffer = new StringBuilder();
        String bufferSection = null;

        for (Chunk chunk : chunks) {
            // 块够长，且 buffer 为空 → 直接输出
            if (chunk.content().length() >= MIN_CHUNK_LENGTH && buffer.length() == 0) {
                result.add(new Chunk(result.size(), chunk.content(), chunk.charCount(), chunk.sectionPath()));
                continue;
            }

            // 尝试并入 buffer
            if (buffer.length() + chunk.content().length() <= chunkSize) {
                buffer.append(chunk.content());
                if (bufferSection == null) {
                    bufferSection = chunk.sectionPath();
                }
            } else {
                // buffer 加不下了 → 先输出 buffer，再处理当前块
                if (buffer.length() > 0) {
                    String content = buffer.toString();
                    result.add(new Chunk(result.size(), content, content.length(), bufferSection));
                }
                buffer = new StringBuilder(chunk.content());
                bufferSection = chunk.sectionPath();
            }
        }

        // 处理残留的 buffer
        if (buffer.length() > 0) {
            String content = buffer.toString();
            // 若 buffer 过短且已有结果 → 并入最后一个块
            if (content.length() < MIN_CHUNK_LENGTH && !result.isEmpty()) {
                Chunk last = result.remove(result.size() - 1);
                String mergedContent = last.content() + "\n" + content;
                result.add(new Chunk(result.size(), mergedContent, mergedContent.length(), last.sectionPath()));
            } else {
                result.add(new Chunk(result.size(), content, content.length(), bufferSection));
            }
        }

        // ⚠️ 重新编号，保证 index 连续（合并后原有的 index 会不连续）
        List<Chunk> reindexed = new ArrayList<>(result.size());
        for (int i = 0; i < result.size(); i++) {
            Chunk c = result.get(i);
            reindexed.add(new Chunk(i, c.content(), c.charCount(), c.sectionPath()));
        }
        return reindexed;
    }

    /**
     * 语义段落（内部使用）。
     *
     * @param text        段落内容
     * @param sectionPath 所属章节路径
     */
    private record Segment(String text, String sectionPath) {
    }
}
