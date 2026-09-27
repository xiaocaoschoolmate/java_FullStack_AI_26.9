package com.smartreserve.vo.admin;

import lombok.Data;

import java.io.Serial;
import java.io.Serializable;

/**
 * 预聚合表的「全局累计」聚合结果（Mapper 行映射用）。
 *
 * <p>⚠️ 用 {@code @Data} 的 setter 映射而不是 record 构造器映射：
 * record 需要开启 MyBatis 的构造器参数名映射（{@code argNameBasedConstructorAutoMapping}），
 * setter 映射在任何配置下都能工作。</p>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
public class DashboardTotalsVO implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    /** 累计下单量 */
    private Long totalOrders;

    /** 累计支付金额（分） */
    private Long totalRevenueCent;

    /** 累计 AI 问答量 */
    private Long totalAiChats;
}