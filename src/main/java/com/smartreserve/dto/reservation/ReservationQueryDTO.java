package com.smartreserve.dto.reservation;

import com.smartreserve.dto.common.PageQuery;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.io.Serial;
import java.time.LocalDateTime;

/**
 * 预约单列表查询 DTO  承载「我的预约」与「运营订单查询」的筛选条件
 *      继承 PageQuery
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@EqualsAndHashCode(callSuper = true)
@Schema(description = "预约单列表查询条件")
public class ReservationQueryDTO extends PageQuery {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 订单状态筛选
     *
     */
    @Schema(description = "订单状态码（不传表示全部）", example = "10")
    private Integer status;

    /**
     * 场次 ID 筛选
     */
    @Schema(description = "场次ID筛选")
    private Long sessionId;

    /**
     * 订单号（精确查询）
     */
    @Schema(description = "订单号（精确查询）")
    private String orderNo;

    /**
     * 用户 IDC 端从登录态获取，忽略此字段
     *
     */
    @Schema(description = "用户ID（仅运营端使用）")
    private Long userId;

    /**
     * 创建时间起（含）
     */
    @Schema(description = "创建时间起（yyyy-MM-dd HH:mm:ss）")
    private LocalDateTime startTime;

    /**
     * 创建时间止（不含）
     */
    @Schema(description = "创建时间止（yyyy-MM-dd HH:mm:ss）")
    private LocalDateTime endTime;
}
