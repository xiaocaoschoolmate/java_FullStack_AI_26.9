package com.smartreserve.vo.reservation;

import com.smartreserve.common.enums.CancelReason;
import com.smartreserve.common.enums.OrderStatus;
import com.smartreserve.entity.ReservationOrder;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.io.Serial;
import java.io.Serializable;
import java.time.LocalDateTime;

/**
 * 预约单响应 VO  定义预约单接口返回给前端的数据结构
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@Schema(description = "预约单信息")
public class ReservationOrderVO implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 订单 ID。
     */
    @Schema(description = "订单ID")
    private Long id;

    /**
     * 订单号。
     */
    @Schema(description = "订单号", example = "R202609161830001234")
    private String orderNo;

    /**
     * 场次 ID。
     */
    @Schema(description = "场次ID")
    private Long sessionId;

    /**
     * 场次标题。
     */
    @Schema(description = "场次标题")
    private String sessionTitle;

    /**
     * 场次开始时间。
     */
    @Schema(description = "场次开始时间")
    private LocalDateTime sessionStartTime;

    /**
     * 票种名称。
     */
    @Schema(description = "票种名称")
    private String ticketTypeName;

    /**
     * 数量。
     */
    @Schema(description = "预约数量", example = "1")
    private Integer quantity;

    /**
     * 订单状态码。
     */
    @Schema(description = "订单状态码", example = "10")
    private Integer status;

    /**
     * <b>订单状态文案</b>（由服务端提供，前端直接展示）。
     */
    @Schema(description = "订单状态文案", example = "待支付")
    private String statusDesc;

    /**
     * 应付金额（分）。
     */
    @Schema(description = "应付金额（分）", example = "5000")
    private Integer totalAmountCent;

    /**
     * 应付金额（元，字符串）。
     * <p>⚠️ 用 String 而非 double，避免前端浮点精度问题。</p>
     */
    @Schema(description = "应付金额（元）", example = "50.00")
    private String amountYuan;

    /**
     * 支付截止时间。
     */
    @Schema(description = "支付截止时间")
    private LocalDateTime expireTime;

    /**
     * <b>支付倒计时剩余秒数</b>（由服务端计算，≤ 0 表示已超时）。
     */
    @Schema(description = "支付倒计时剩余秒数（≤0 表示已超时）", example = "843")
    private Long countdownSeconds;

    /**
     * 创建时间。
     */
    @Schema(description = "创建时间")
    private LocalDateTime createTime;

    /**
     * 支付时间。
     */
    @Schema(description = "支付时间")
    private LocalDateTime payTime;

    /**
     * 取消原因文案。
     */
    @Schema(description = "取消原因文案")
    private String cancelReasonDesc;

    /**
     * 是否可取消。
     * <p>由服务端判断，前端据此决定是否显示「取消」按钮。</p>
     */
    @Schema(description = "是否可取消")
    private Boolean cancellable;

    /**
     * 是否可支付。
     */
    @Schema(description = "是否可支付")
    private Boolean payable;

    /**
     * 从实体转换为 VO。
     *
     * <p><b>⚠️ 注意</b>：本方法只做「实体字段 → VO 字段」的搬运，
     * 涉及其他表的字段（如 {@code sessionTitle}）需要调用方补充设置。</p>
     *
     * @param entity 预约单实体
     * @return VO 对象
     */
    public static ReservationOrderVO from(ReservationOrder entity) {
        if (entity == null) {
            return null;
        }
        ReservationOrderVO vo = new ReservationOrderVO();
        vo.setId(entity.getId());
        vo.setOrderNo(entity.getOrderNo());
        vo.setSessionId(entity.getSessionId());
        vo.setSessionStartTime(entity.getSessionStartTime());
        vo.setTicketTypeName(entity.getTicketTypeName());
        vo.setQuantity(entity.getQuantity());
        vo.setStatus(entity.getStatus());
        vo.setTotalAmountCent(entity.getTotalAmountCent());
        vo.setExpireTime(entity.getExpireTime());
        vo.setCreateTime(entity.getCreateTime());
        vo.setPayTime(entity.getPayTime());

        // 状态文案：由服务端提供，前端零维护
        OrderStatus orderStatus = OrderStatus.ofNullable(entity.getStatus());
        vo.setStatusDesc(orderStatus == null ? "未知" : orderStatus.getDesc());

        // 金额：分 → 元（字符串，避免浮点精度问题）
        int cent = entity.payableAmountCent();
        vo.setAmountYuan(String.format("%.2f", cent / 100.0));

        // 倒计时：服务端计算绝对秒数，前端只做倒数展示
        if (entity.getExpireTime() != null) {
            long seconds = java.time.Duration.between(
                    LocalDateTime.now(), entity.getExpireTime()).getSeconds();
            vo.setCountdownSeconds(seconds);
        } else {
            vo.setCountdownSeconds(0L);
        }

        // 取消原因文案
        CancelReason cancelReason = entity.cancelReason();
        vo.setCancelReasonDesc(cancelReason == null ? null : cancelReason.getDesc());

        // 操作权限判断：由服务端决定，前端只负责展示按钮
        vo.setCancellable(entity.cancellable());
        vo.setPayable(orderStatus == OrderStatus.PENDING_PAY && !entity.isExpired());

        return vo;
    }
}
