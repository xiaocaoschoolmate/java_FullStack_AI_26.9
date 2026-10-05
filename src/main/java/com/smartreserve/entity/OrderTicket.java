package com.smartreserve.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.io.Serial;
import java.time.LocalDateTime;

/**
 * 票券明细实体（对应表 t_order_ticket）—— 出票的最终产物
 *     记录订单下每一张票的信息，是现场核销的操作对象
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("t_order_ticket")
@Schema(description = "票券明细")
public class OrderTicket extends BaseEntity {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 所属订单 ID。
     */
    @Schema(description = "所属订单ID")
    private Long orderId;

    /**
     * 所属订单号（冗余，便于核销时直接定位订单）。
     */
    @Schema(description = "所属订单号")
    private String orderNo;

    /**
     * 票号（<b>唯一</b>）。
     * <p>唯一索引 {@code uk_ticket_no} 是出票幂等的物理保证。</p>
     */
    @Schema(description = "票号（唯一）", example = "T20260916183000123401")
    private String ticketNo;

    /**
     * 核销二维码内容（含签名，防止伪造）。
     */
    @Schema(description = "核销二维码内容")
    private String qrCode;

    /**
     * 用户 ID（冗余，用于「我的票券」查询）。
     */
    @Schema(description = "用户ID")
    private Long userId;

    /**
     * 场次 ID（冗余，用于按场次统计核销率）。
     */
    @Schema(description = "场次ID")
    private Long sessionId;

    /**
     * 票种 ID（冗余）。
     */
    @Schema(description = "票种ID")
    private Long ticketTypeId;

    /**
     * 座位号（如有）。
     */
    @Schema(description = "座位号")
    private String seatNo;

    /**
     * 票券状态。1 未核销 / 2 已核销 / 3 已作废。
     */
    @Schema(description = "票券状态：1未核销 2已核销 3已作废", example = "1")
    private Integer status;

    /**
     * 核销时间。
     */
    @Schema(description = "核销时间")
    private LocalDateTime checkInTime;

    /**
     * 核销操作人（运营账号 ID，如现场检票员）。
     */
    @Schema(description = "核销操作人ID")
    private Long checkInBy;

    /**
     * 判断票券是否可核销。
     *
     * @return true 表示可核销
     */
    public boolean checkInable() {
        return status != null && status == 1;
    }
}
