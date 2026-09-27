package com.smartreserve.dto.reservation;

import com.smartreserve.common.constant.BizConstants;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.io.Serial;
import java.io.Serializable;

/**
 * 提交预约请求 DTO
 *
 * <p><b>职责</b>：接收 C 端用户抢票请求的参数，是<b>预约主链路的入口</b>。</p>
 *
 * <p><b>一、为什么必须有 {@code requestId}（幂等号）</b></p>
 * <ul>
 *   <li><b>用户会连点</b>：抢票时用户紧张，很容易连点多次。</li>
 *   <li><b>网络会重试</b>：弱网环境下，客户端 SDK 可能自动重试。</li>
 *   <li><b>脚本会重放</b>：黄牛脚本会重复发送同一请求。</li>
 *   <li>若没有幂等号，以上三种情况都会生成多张订单 ——
 *       用户被扣两次钱，或库存被同一个人占满。</li>
 * </ul>
 * <p>⚠️ <b>幂等号必须由客户端生成</b>：
 * 客户端在<b>发起请求前</b>生成 UUID 并复用，
 * 才能保证「同一次业务意图」对应同一个 requestId。
 * 若由服务端生成，每次请求都会得到新值，幂等机制完全失效。</p>
 *
 * <p><b>二、为什么 {@code quantity} 有 {@code @Max(2)} 的硬上限</b></p>
 * <ul>
 *   <li>业务上限由「场次/票种配置」决定（可动态调整），
 *       但代码层面必须有一个<b>绝对上限</b>兜底。</li>
 *   <li>若前端被绕过，直接传 {@code quantity=9999}，
 *       会一次性占满整个场次的库存。</li>
 *   <li><b>「配置化上限」+「代码硬上限」双层防护</b>是安全设计的通用模式。</li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>{@code @NotNull} vs {@code @NotBlank} vs {@code @NotEmpty}</b>：
 *       <ul>
 *         <li>{@code @NotNull}：只判 null，空字符串 {@code ""} 能通过</li>
 *         <li>{@code @NotEmpty}：判 null 且长度 &gt; 0，但 {@code "   "}（纯空格）能通过</li>
 *         <li>{@code @NotBlank}：判 null 且 trim 后长度 &gt; 0 —— <b>字符串校验首选它</b></li>
 *       </ul></li>
 *   <li><b>校验注解必须配合 {@code @Valid}</b>：在 Controller 方法参数上写
 *       {@code @Valid @RequestBody ReservationSubmitDTO dto}，
 *       否则注解<b>完全不生效</b>（这是最常见的「校验不生效」原因）。</li>
 *   <li><b>{@code message} 字段是给用户看的</b>：应写成用户能理解的话
 *       （如「预约数量必须在 1~2 之间」），而不是「quantity out of range」。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@Schema(description = "提交预约请求")
public class ReservationSubmitDTO implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 场次 ID。
     */
    @NotNull(message = "场次ID不能为空")
    @Schema(description = "场次ID", requiredMode = Schema.RequiredMode.REQUIRED)
    private Long sessionId;

    /**
     * 票种 ID。
     */
    @NotNull(message = "票种ID不能为空")
    @Schema(description = "票种ID", requiredMode = Schema.RequiredMode.REQUIRED)
    private Long ticketTypeId;

    /**
     * 预约数量。
     */
    @NotNull(message = "预约数量不能为空")
    @Min(value = 1, message = "预约数量至少为 1")
    @Max(value = BizConstants.MAX_QUANTITY_PER_ORDER, message = "单次预约数量不能超过 2 张")
    @Schema(description = "预约数量（1~2）", example = "1", requiredMode = Schema.RequiredMode.REQUIRED)
    private Integer quantity;

    /**
     * <b>幂等号</b> —— 客户端生成的 UUID。
     */
    @NotBlank(message = "幂等号不能为空")
    @Size(max = 64, message = "幂等号长度不能超过 64")
    @Schema(description = "幂等号（客户端生成的 UUID，用于防止重复提交）",
            example = "a1b2c3d4e5f6a7b8c9d0e1f2a3b4c5d6",
            requiredMode = Schema.RequiredMode.REQUIRED)
    private String requestId;

    /**
     * 凭证码（凭证兑换票必填）。
     */
    @Size(max = 64, message = "凭证码长度不能超过 64")
    @Schema(description = "凭证码（凭证兑换票必填）")
    private String voucherCode;

    /**
     * 备注。
     */
    @Size(max = 255, message = "备注长度不能超过 255")
    @Schema(description = "备注")
    private String remark;
}
