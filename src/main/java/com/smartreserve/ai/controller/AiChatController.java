package com.smartreserve.ai.controller;

import com.smartreserve.ai.dto.AiChatRequestDTO;
import com.smartreserve.ai.service.AiChatService;
import com.smartreserve.ai.vo.AiChatAnswerVO;
import com.smartreserve.common.annotation.RateLimit;
import com.smartreserve.common.context.UserContext;
import com.smartreserve.common.exception.BizException;
import com.smartreserve.common.result.Result;
import com.smartreserve.common.result.ResultCode;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import reactor.core.publisher.Flux;

import java.io.IOException;
import java.util.Set;

/**
 * AI 客服接口
 *
 * <p><b>【在业务链路中的位置和作用】</b>：RAG 链路的 HTTP 入口。</p>
 *
 * <p><b>【涉及的技术原理】</b></p>
 * <ol>
 *   <li><b>⚠️ 流式接口为什么不能用 {@code Result<T>} 包装</b>：
 *       <pre>
 *   本项目所有接口统一返回 {@code Result<T>}。但流式（SSE）是例外：
 *     · SSE 响应体是「一串连续的 data: 事件流」，不是一次性返回的 JSON 对象
 *     · 一旦开始流式输出，HTTP 状态码已发送（200），无法再返回 4xx/5xx
 *     → 错误必须以「流内事件」的形式传递，而不是 HTTP 状态码

 *   所以本类提供两个接口：
 *     · /ask        非流式，返回 {@code Result<AiChatAnswerVO>}
 *     · /ask/stream 流式，返回 {@code Flux<String>}（SSE）
 *       </pre></li>
 *
 *   <li><b>⚠️ 为什么 SSE 比 WebSocket 更适合 LLM 场景</b>：
 *       <table border="1">
 *         <tr><th>维度</th><th>SSE</th><th>WebSocket</th></tr>
 *         <tr><td>通信方向</td><td>单向（服务端 → 客户端）</td><td>双向</td></tr>
 *         <tr><td>协议</td><td>✅ 纯 HTTP，无需特殊支持</td><td>需协议升级（101）</td></tr>
 *         <tr><td>自动重连</td><td>✅ 浏览器原生支持</td><td>需自己实现</td></tr>
 *         <tr><td>适用场景</td><td>✅ <b>LLM 流式输出（只需服务端推）</b></td>
 *             <td>聊天室、协同编辑（需双向）</td></tr>
 *       </table>
 *       <b>LLM 场景只需要「服务端持续推 token」，SSE 完全够用且更简单。</b></li>
 *
 *   <li><b>⚠️ AI 接口必须限流（成本控制）</b>：
 *       每次 LLM 调用都是真金白银。不加限流的话，
 *       一个脚本就能刷爆账户余额。
 *       本项目用 {@code @RateLimit} 按用户维度限制（默认 10 次/分钟）。</li>
 * </ol>
 *
 * <p><b>【业务边界处理】</b></p>
 * <table border="1">
 *   <tr><th>场景</th><th>处理</th></tr>
 *   <tr><td>AI 模块未启用</td>
 *       <td>抛 {@code AI_MODULE_DISABLED}，提示「功能暂未启用」</td></tr>
 *   <tr><td>未登录提问</td>
 *       <td>允许（游客可问）—— 但 ⚠️ 生产环境应移除白名单并加更严格的限流</td></tr>
 *   <tr><td>上传非法格式</td>
 *       <td>扩展名白名单校验 + 大小校验，拒绝并给出明确原因</td></tr>
 *   <tr><td>流式过程中出错</td>
 *       <td>在 Flux 内 onErrorResume 返回兜底话术，<b>不让连接异常断开</b></td></tr>
 * </table>
 *
 * <p><b>【并发扩大 10 倍会先出什么问题】</b></p>
 * <ol>
 *   <li><b>最先出问题：SSE 长连接占用的线程</b>。
 *       流式响应可能持续 10 秒以上，传统「一请求一线程」下
 *       1 万并发需要 1 万 OS 线程。
 *       <b>应对</b>：本项目已在 application.yml 启用
 *       {@code spring.threads.virtual.enabled=true}，
 *       Tomcat 会用虚拟线程处理请求 → 同样并发只需少量载体线程。</li>
 *   <li><b>其次是 LLM 调用成本</b>。
 *       <b>缓存是最高性价比的手段</b>（客服问题重复率 60%~80%）。</li>
 *   <li><b>再次是上传接口的带宽</b>。
 *       <b>应对</b>：改用预签名 URL 直传对象存储，应用不碰文件字节流。</li>
 * </ol>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Validated
@RestController
@RequestMapping("/api/ai/chat")
@RequiredArgsConstructor
@Tag(name = "AI智能客服", description = "RAG 知识问答与知识库管理")
public class AiChatController {

    private final AiChatService aiChatService;

    /**
     * 允许的文件扩展名白名单。
     * <p>⚠️ 只校验扩展名是「基础防护」，严格的实现还应校验文件魔数。</p>
     */
    private static final Set<String> ALLOWED_EXTENSIONS =
            Set.of("pdf", "md", "markdown", "txt", "docx", "doc", "html", "htm");

    // ==================================================================================
    //  一、问答
    // ==================================================================================

    /**
     * AI 问答（非流式）。
     *
     * @param dto 提问参数
     * @return 回答（含引用出处）
     */
    @Operation(summary = "AI问答（非流式）",
            description = "基于知识库检索增强生成回答。知识库无匹配时返回兜底话术并提示转人工")
    @RateLimit(key = "ai:ask", limit = 10, window = 60,
            dimension = RateLimit.Dimension.USER,
            message = "提问过于频繁，请稍后再试")
    @PostMapping("/ask")
    public Result<AiChatAnswerVO> ask(@Valid @RequestBody AiChatRequestDTO dto) {
        Long userId = UserContext.getUserId();
        AiChatAnswerVO answer = aiChatService.ask(userId, dto);
        return Result.ok(answer);
    }

    /**
     * AI 问答（流式，SSE）。
     *
     * <p>⚠️ 返回 {@code text/event-stream}，前端用 EventSource 或 fetch + ReadableStream 解析。</p>
     *
     * @param dto 提问参数
     * @return 流式片段
     */
    @Operation(summary = "AI问答（流式）",
            description = "SSE 流式返回，用户 1 秒内可见首字。⚠️ 响应不是 Result 结构，"
                    + "前端需按 SSE 协议解析")
    @RateLimit(key = "ai:ask:stream", limit = 10, window = 60,
            dimension = RateLimit.Dimension.USER,
            message = "提问过于频繁，请稍后再试")
    @PostMapping(value = "/ask/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> askStream(@Valid @RequestBody AiChatRequestDTO dto) {
        Long userId = UserContext.getUserId();
        log.info("[AI问答-流式] userId={}, questionLength={}",
                userId, dto.getQuestion() == null ? 0 : dto.getQuestion().length());
        return aiChatService.askStream(userId, dto);
    }

    // ==================================================================================
    //  二、知识库管理
    // ==================================================================================

    /**
     * 上传知识文档（运营端）。
     *
     * <p>⚠️ <b>本接口必须快速返回</b>：解析与向量化走 MQ 异步处理。</p>
     *
     * @param file  上传的文件
     * @param title 文档标题（不传则用文件名）
     * @return 文档 ID
     */
    @Operation(summary = "上传知识文档",
            description = "上传 FAQ 文档（PDF/Word/Markdown/TXT）。异步向量化，接口立即返回文档ID")
    @PostMapping("/document/upload")
    public Result<Long> uploadDocument(
            @Parameter(description = "文档文件", required = true)
            @RequestParam("file") MultipartFile file,
            @Parameter(description = "文档标题（不传则使用文件名）")
            @RequestParam(required = false) String title) throws IOException {

        Long opsUserId = UserContext.getOpsUserId();

        // ---------- 文件安全校验 ----------
        if (file == null || file.isEmpty()) {
            return Result.fail(ResultCode.AI_DOCUMENT_PARSE_FAILED, "上传文件不能为空");
        }

        String originalFilename = file.getOriginalFilename();
        // ⚠️ 扩展名白名单：不能只信任 Content-Type（客户端可伪造）
        if (!isAllowedExtension(originalFilename)) {
            return Result.fail(ResultCode.AI_DOCUMENT_PARSE_FAILED,
                    "不支持的文件格式，仅支持 pdf / word / markdown / txt / html");
        }

        String docTitle = (title == null || title.isBlank())
                ? stripExtension(originalFilename) : title;

        log.info("[知识库上传] fileName={}, size={}B, title={}, opsUserId={}",
                originalFilename, file.getSize(), docTitle, opsUserId);

        Long docId = aiChatService.uploadDocument(
                docTitle, originalFilename, file.getContentType(),
                file.getBytes(), opsUserId);

        return Result.ok(docId, "文档已上传，正在后台解析与向量化");
    }

    /**
     * 重建文档向量（运营端）。
     *
     * @param docId 文档 ID
     * @return 操作结果
     */
    @Operation(summary = "重建文档向量",
            description = "文档内容更新后重建向量。采用「新版本先写完再原子切换」，不影响线上检索")
    @PostMapping("/document/rebuild/{docId}")
    public Result<Void> rebuildDocument(
            @Parameter(description = "文档ID", required = true)
            @PathVariable Long docId) {

        aiChatService.rebuildDocumentVector(docId);
        return Result.ok(null, "已触发重建，完成后自动切换");
    }

    /**
     * 提交回答反馈。
     *
     * @param messageId 消息 ID
     * @param useful    是否有用
     * @return 操作结果
     */
    @Operation(summary = "回答反馈", description = "对 AI 回答点赞/点踩，用于改进知识库质量")
    @PostMapping("/feedback/{messageId}")
    public Result<Void> submitFeedback(
            @Parameter(description = "消息ID", required = true)
            @PathVariable Long messageId,
            @Parameter(description = "是否有用", required = true)
            @RequestParam Boolean useful) {

        aiChatService.submitFeedback(UserContext.getUserId(), messageId,
                Boolean.TRUE.equals(useful));
        return Result.ok(null, "感谢反馈");
    }

    // ==================================================================================
    //  私有辅助方法
    // ==================================================================================

    /**
     * 校验文件扩展名。
     *
     * <p>⚠️ <b>为什么不能只校验 Content-Type</b>：它由客户端提供，可以随意伪造。
     * 攻击者可以把 {@code .exe} 改名成 {@code .pdf} 并伪造 Content-Type。
     * 更严格的做法是校验「文件魔数」（读取文件头几个字节判断真实类型）。</p>
     *
     * @param fileName 文件名
     * @return true 表示允许
     */
    private boolean isAllowedExtension(String fileName) {
        if (fileName == null || !fileName.contains(".")) {
            return false;
        }
        String ext = fileName.substring(fileName.lastIndexOf('.') + 1).toLowerCase();
        return ALLOWED_EXTENSIONS.contains(ext);
    }

    /**
     * 去掉文件扩展名。
     *
     * @param fileName 文件名
     * @return 不含扩展名的文件名
     */
    private String stripExtension(String fileName) {
        if (fileName == null) {
            return "未命名文档";
        }
        int dotIndex = fileName.lastIndexOf('.');
        return dotIndex > 0 ? fileName.substring(0, dotIndex) : fileName;
    }
}
