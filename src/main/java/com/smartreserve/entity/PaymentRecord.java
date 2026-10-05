package com.smartreserve.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.io.Serial;
import java.time.LocalDateTime;

/**
 * 支付流水实体（对应表 t_payment_record）  记录每一次「支付尝试」的完整过程，是资金侧的对账依据与幂等载体
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("t_payment_record")
@Schema(description = "支付流水")
public class PaymentRecord extends BaseEntity {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 我方支付单号（<b>唯一</b>，幂等载体）。
     */
    @Schema(description = "我方支付单号（唯一）")
    private String outTradeNo;

    /**
     * 关联的预约单号。
     */
    @Schema(description = "关联预约单号")
    private String orderNo;

    /**
     * 支付渠道。1 微信 / 2 支付宝 / 3 模拟支付。
     */
    @Schema(description = "支付渠道：1微信 2支付宝 3模拟支付", example = "3")
    private Integer channel;

    /**
     * 支付金额（分）。
     * <p>⚠️ 必须与订单应付金额一致，回调时要做校验。</p>
     */
    @Schema(description = "支付金额（分）", example = "5000")
    private Integer amountCent;

    /**
     * 支付状态。0 待支付 / 1 成功 / 2 失败 / 3 已退款。
     */
    @Schema(description = "支付状态：0待支付 1成功 2失败 3已退款", example = "1")
    private Integer status;

    /**
     * 渠道流水号（渠道生成，退款时需要）。
     */
    @Schema(description = "渠道流水号")
    private String channelTradeNo;

    /**
     * 回调通知时间。
     */
    @Schema(description = "回调通知时间")
    private LocalDateTime notifyTime;

    /**
     * 原始回调报文（对账与纠纷取证用）。
     */
    @Schema(description = "原始回调报文")
    private String rawNotify;

    /**
     * 失败原因（渠道返回的错误描述）。
     */
    @Schema(description = "失败原因")
    private String failReason;

    /**
     * 判断该笔支付是否已成功。
     *
     * @return true 表示成功
     */
    public boolean isSuccess() {
        return status != null && status == 1;
    }
}
