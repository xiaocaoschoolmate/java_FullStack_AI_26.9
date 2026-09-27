package com.smartreserve.vo.admin;

import lombok.Data;

import java.io.Serial;
import java.io.Serializable;

/**
 * 预聚合任务的「数据源行」：按场次分组聚合一天的业务数据。
 *
 * <p>来源是业务表（{@code t_reservation_order}）而不是预聚合表 ——
 * 预聚合任务本身就是「唯一允许扫描业务表做统计」的地方。</p>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
public class DailyStatRowVO implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    private Long sessionId;

    private Long orderCnt;

    private Long paidCnt;

    private Long paidAmountCent;

    private Long cancelCnt;

    private Long refundCnt;
}