package com.smartreserve.vo.admin;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.io.Serial;
import java.io.Serializable;
import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 运营看板 - 每日订单趋势点 VO
 *
 * <p>前端 ECharts 直接消费：{@code date} 作 x 轴、{@code count} 画折线、{@code revenue} 画柱状。</p>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@Schema(description = "每日订单趋势")
public class DailyOrderVO implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    @Schema(description = "统计日期")
    private LocalDate date;

    @Schema(description = "当日下单量")
    private Long count;

    @Schema(description = "当日支付金额（元）")
    private BigDecimal revenue;
}