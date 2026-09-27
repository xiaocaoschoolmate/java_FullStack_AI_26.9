package com.smartreserve.vo.admin;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.io.Serial;
import java.io.Serializable;
import java.math.BigDecimal;

/**
 * 运营看板 - 顶部统计卡片 VO
 *
 * <p>字段与前端 Dashboard 的四个卡片一一对应：
 * 总用户数 / 总订单数 / 总营收 / AI 对话数。</p>
 *
 * <p>⚠️ {@code totalRevenue} 单位是<b>元</b>（已由分转换），
 * 因为前端直接展示 {@code ¥{{ totalRevenue.toLocaleString() }}}；
 * 而库里的 {@code paid_amount_cent} 是分，转换在服务层完成。</p>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@Schema(description = "运营看板统计卡片")
public class DashboardStatsVO implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    @Schema(description = "总用户数")
    private Long totalUsers;

    @Schema(description = "总订单数（来自预聚合表累计）")
    private Long totalOrders;

    @Schema(description = "总营收（元）")
    private BigDecimal totalRevenue;

    @Schema(description = "AI 对话总数")
    private Long aiChats;
}