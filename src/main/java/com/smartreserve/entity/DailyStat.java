package com.smartreserve.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.io.Serial;
import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 预聚合统计实体（对应表 t_daily_stat）
 *
 * <p><b>职责</b>：按「日期 + 场次」预聚合业务指标，供运营看板直接读取。</p>
 *
 * <p><b>为什么看板必须走预聚合表，而不是每次实时 SUM 订单表</b></p>
 * <table border="1">
 *   <tr><th>方案</th><th>问题</th></tr>
 *   <tr><td>看板每次实时 {@code SELECT SUM(...) FROM t_reservation_order}</td>
 *       <td>订单表是<b>写多读多</b>的核心表，大范围聚合会扫大量行，
 *           与抢票请求争抢 buffer pool 与 IO。数据量上来后，
 *           「运营点一下看板」就可能拖慢「用户抢票」</td></tr>
 *   <tr><td>预聚合（本项目）</td>
 *       <td>聚合在定时任务里做（可放到业务低峰期），看板查询退化为
 *           「按 stat_date 范围查几十行」，恒定毫秒级</td></tr>
 * </table>
 *
 * <p><b>⚠️ 设计要点</b></p>
 * <ul>
 *   <li><b>{@code sessionId = 0} 表示「全局汇总」</b>：一个日期既有全局行，
 *       也有每个场次各一行。唯一索引 {@code uk_stat_date_session(stat_date, session_id)}
 *       保证同一日期同一场次只有一行，因此聚合任务可以放心重复执行。</li>
 *   <li><b>聚合任务必须幂等</b>：任务重跑（重启补偿、人工触发）不能把数字翻倍，
 *       所以写入一律用 {@code INSERT ... ON DUPLICATE KEY UPDATE}（覆盖而非累加）。</li>
 *   <li><b>金额单位是「分」</b>（{@code paid_amount_cent}），与全项目一致，
 *       避免浮点误差；展示层再除 100 转元。</li>
 * </ul>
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