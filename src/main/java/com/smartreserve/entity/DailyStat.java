package com.smartreserve.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.io.Serial;
import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 预聚合统计实体（对应表 t_daily_stat）  按「日期 + 场次」预聚合业务指标，供运营看板直接读取
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("t_daily_stat")
@Schema(description = "预聚合统计（按日期+场次）")
public class DailyStat extends BaseEntity {

    @Serial
    private static final long serialVersionUID = 1L;

    /** 全局汇总行的 session_id 取值 */
    public static final long GLOBAL_SESSION_ID = 0L;

    @Schema(description = "统计日期")
    private LocalDate statDate;

    @Schema(description = "场次ID（0 表示全局汇总）")
    private Long sessionId;

    @Schema(description = "曝光量")
    private Integer pv;

    @Schema(description = "独立访客数")
    private Integer uv;

    @Schema(description = "下单量")
    private Integer orderCnt;

    @Schema(description = "支付量")
    private Integer paidCnt;

    @Schema(description = "支付金额（分）")
    private Long paidAmountCent;

    @Schema(description = "取消量")
    private Integer cancelCnt;

    @Schema(description = "退款量")
    private Integer refundCnt;

    @Schema(description = "候补量")
    private Integer waitlistCnt;

    @Schema(description = "AI 问答量")
    private Integer aiQaCnt;

    @Schema(description = "AI 自助解决率（0~1）")
    private BigDecimal aiResolveRate;
}