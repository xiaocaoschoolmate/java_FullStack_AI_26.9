package com.smartreserve.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.smartreserve.common.enums.CancelReason;
import com.smartreserve.common.enums.OrderStatus;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.io.Serial;
import java.time.LocalDateTime;

/**
 * 预约单实体（对应表 t_reservation_order）—— <b>本项目最核心的实体</b>
 * 承载一次预约的完整生命周期，是状态机的宿主
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("t_reservation_order")
@Schema(description = "预约单")
public class ReservationOrder extends BaseEntity {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 对外订单号。
     */
    @Schema(description = "对外订单号", example = "R202609161830001234")
    private String orderNo;

    /**
     * 下单用户 ID。
     */
    @Schema(description = "下单用户ID")
    private Long userId;

    /**
     * 场次 ID。
     */
    @Schema(description = "场次ID")
    private Long sessionId;

    /**
     * 场次开始时间（冗余快照，用于列表排序展示）。
     */
    @Schema(description = "场次开始时间（冗余）")
    private LocalDateTime sessionStartTime;

    /**
     * 票种 ID。
     */
    @Schema(description = "票种ID")
    private Long ticketTypeId;

    /**
     * 票种名称（快照，票种改名不影响历史订单）。
     */
    @Schema(description = "票种名称（下单时快照）")
    private String ticketTypeName;

    /**
     * 预约数量。
     */
    @Schema(description = "预约数量", example = "1")
    private Integer quantity;

    /**
     * 下单时单价（分，快照）。
     */
    @Schema(description = "下单时单价（分，快照）", example = "5000")
    private Integer unitPriceCent;

    /**
     * 应付总额（分，快照）。
     */
    @Schema(description = "应付总额（分，快照）", example = "5000")
    private Integer totalAmountCent;

    /**
     * 订单状态码。
     * <p>0 已受理 / 10 待支付 / 20 支付中 / 30 已支付 / 40 已核销 /
     * 50 已取消 / 60 超时关闭 / 70 退款中 / 80 已退款 / 90 异常。</p>
     */
    @Schema(description = "订单状态码：0已受理 10待支付 20支付中 30已支付 40已核销 50已取消 60超时关闭 70退款中 80已退款 90异常",
            example = "10")
    private Integer status;

    /**
     * 幂等号（前端生成的 UUID）。
     * <p>配合 {@code uk_request_id} 唯一索引，是防重复提交的最后一道防线。</p>
     */
    @Schema(description = "幂等号（客户端生成）")
    private String requestId;

    /**
     * 支付截止时间。
     */
    @Schema(description = "支付截止时间")
    private LocalDateTime expireTime;

    /**
     * 支付成功时间。
     */
    @Schema(description = "支付成功时间")
    private LocalDateTime payTime;

    /**
     * 取消时间。
     */
    @Schema(description = "取消时间")
    private LocalDateTime cancelTime;

    /**
     * 取消原因码。
     * <p>1 用户取消 / 2 超时 / 3 运营取消 / 4 支付失败 / 5 风控拦截 / 6 系统异常。</p>
     */
    @Schema(description = "取消原因：1用户取消 2超时 3运营取消 4支付失败 5风控拦截 6系统异常")
    private Integer cancelReason;

    /**
     * 来源渠道。1 小程序 / 2 App / 3 H5 / 4 运营代下单。
     */
    @Schema(description = "来源渠道：1小程序 2App 3H5 4运营代下单", example = "1")
    private Integer source;

    /**
     * 备注。
     */
    @Schema(description = "备注")
    private String remark;

    // ==================================================================================
    //  领域方法（充血模型）
    // ==================================================================================

    /**
     * 获取状态枚举。
     *
     * <p><b>为什么提供这个方法</b>：业务代码里到处写
     * {@code OrderStatus.of(order.getStatus())} 很啰嗦，
     * 而且容易忘记转换直接比较数字。提供该方法后，
     * 调用点变成 {@code order.status().isFinal()}，既短又不会出错。</p>
     *
     * @return 状态枚举
     */
    public OrderStatus status() {
        return OrderStatus.of(this.status);
    }

    /**
     * 获取取消原因枚举。
     *
     * @return 取消原因枚举，未取消时返回 null
     */
    public CancelReason cancelReason() {
        return this.cancelReason == null ? null : CancelReason.ofNullable(this.cancelReason);
    }

    /**
     * 判断订单是否已过支付截止时间。
     *
     * <p>⚠️ 用<b>服务端时间</b>比较，不用前端传来的时间。</p>
     *
     * @return true 表示已过期
     */
    public boolean isExpired() {
        return expireTime != null && LocalDateTime.now().isAfter(expireTime);
    }

    /**
     * 判断订单是否可被用户取消。
     *
     * <p>只有「待支付」状态才允许用户主动取消。已支付的订单需要走退款流程。</p>
     *
     * @return true 表示可取消
     */
    public boolean cancellable() {
        return status() == OrderStatus.PENDING_PAY && !isExpired();
    }

    /**
     * 计算应付金额（分）。
     *
     * @return 应付总额
     */
    public int payableAmountCent() {
        return totalAmountCent == null ? 0 : totalAmountCent;
    }

    /**
     * 是否为免费订单（金额为 0）。
     * <p>免费订单不需要走支付流程，出票后直接进入「已支付」状态。</p>
     *
     * @return true 表示免费
     */
    public boolean isFree() {
        return payableAmountCent() == 0;
    }
}
