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
 * 提交预约请求 DTO  接收C端用户抢票请求的参数，是预约主链路的入口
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
