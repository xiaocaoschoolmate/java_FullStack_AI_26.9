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
 * 预约单响应 VO
 *
 * <p><b>职责</b>：定义预约单接口返回给前端的数据结构。</p>
 *
 * <p><b>一、为什么不能直接返回 Entity（必须转 VO）</b></p>
 * <table border="1">
 *   <tr><th>问题</th><th>直接返回 Entity 的后果</th></tr>
 *   <tr><td>泄露内部字段</td>
 *       <td>{@code deleted}、{@code version} 等内部实现字段被暴露给前端。
 *           前端看到 {@code version} 可能误以为可以自己控制并发</td></tr>
 *   <tr><td>暴露数据模型</td>
 *       <td>数据库加一个字段，接口响应就变了 ——
 *           这是「接口被数据库绑架」的典型症状</td></tr>
 *   <tr><td>无法聚合展示数据</td>
 *       <td>前端要显示「订单状态文案」，Entity 里只有数字码，
 *           前端不得不自己维护一份状态码 → 文案的映射表（重复且易不同步）</td></tr>
 *   <tr><td>无法做字段裁剪</td>
 *       <td>运营端和 C 端需要的字段不同，共用一个 Entity 就会互相妥协</td></tr>
 * </table>
 *
 * <p><b>二、本 VO 的关键设计：{@code statusDesc} 与 {@code countdownSeconds}</b></p>
 * <ul>
 *   <li>{@code statusDesc}：状态的中文描述由<b>服务端</b>提供，
 *       前端直接展示即可。这样改文案只需改 Java 枚举，前端零改动。
 *       ⚠️ 若让前端维护映射表，文案变更时前后端必然不同步。</li>
 *   <li>{@code countdownSeconds}：支付倒计时的剩余秒数由<b>服务端计算</b>。
 *       若让前端用「expireTime - 当前时间」自己算，
 *       用户改一下本地系统时间就能「延长」倒计时（虽然服务端会拒绝，
 *       但体验上会造成困惑）。<b>服务端给绝对秒数，前端只做倒数</b>是最稳的做法。</li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>静态工厂方法 {@code from(Entity)}</b>：把「Entity → VO」的转换逻辑
 *       放在 VO 内部，避免 Service 层出现大段 {@code vo.setXxx(entity.getXxx())}。
 *       ⚠️ 复杂转换（涉及多表聚合）建议用 MapStruct，但简单转换手写更直观。</li>
 *   <li><b>{@code amountYuan}</b>：金额字段同时提供「分」和「元」两种表示。
 *       ⚠️ 元用 String 而非 double —— 前端展示金额时用字符串最安全，
 *       避免 JavaScript 浮点运算带来的精度问题。</li>
 * </ul>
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
