package com.smartreserve.ai.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.io.Serial;
import java.io.Serializable;

/**
 * AI 客服提问请求 DTO
 *
 * <p><b>职责</b>：接收用户向 AI 客服提问的参数。</p>
 *
 * <p><b>设计决策：为什么 {@code chatSessionId} 可以为空</b></p>
 * <ul>
 *   <li>首次提问时还没有会话，服务端会自动创建并返回 ID。</li>
 *   <li>后续提问带上 ID，服务端据此取出历史对话，实现多轮上下文。</li>
 *   <li>⚠️ 若强制要求必填，前端就得先调一个「创建会话」接口，
 *       增加一次无意义的往返。</li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>Prompt 注入防护</b>：{@code question} 的长度限制（500 字）
 *       不只是为了省 token，更是为了防止「超长 Prompt 攻击」——
 *       攻击者可能塞入大量文本试图覆盖 System Prompt 的约束。</li>
 *   <li><b>流式返回</b>：本项目用 SSE（Server-Sent Events）返回流式回答，
 *       因为 LLM 生成完整回答可能需要 3~10 秒，流式能让用户 1 秒内看到首字。
 *       ⚠️ 因此本 DTO 的响应不是普通的 {@code Result<T>}，见 Controller 说明。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@Schema(description = "AI客服提问请求")
public class AiChatRequestDTO implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 会话 ID（首次提问可不传，服务端会自动创建）。
     */
    @Schema(description = "会话ID（首次提问可不传）")
    private Long chatSessionId;

    /**
     * 用户问题。
     */
    @NotBlank(message = "问题内容不能为空")
    @Size(max = 500, message = "问题长度不能超过 500 字")
    @Schema(description = "用户问题", example = "体检当天需要带什么材料？",
            requiredMode = Schema.RequiredMode.REQUIRED)
    private String question;

    /**
     * 是否流式返回。
     * <p>默认 true。⚠️ 流式返回时无法使用 {@code Result} 包装，
     * 需前端按 SSE 协议解析。</p>
     */
    @Schema(description = "是否流式返回（默认 true）", example = "true")
    private Boolean stream = true;
}
