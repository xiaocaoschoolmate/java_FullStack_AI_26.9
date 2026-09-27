package com.smartreserve.common.enums;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * 订单取消原因枚举
 *
 * <p><b>职责</b>：记录预约单为什么被关闭，用于运营分析与责任划分。</p>
 *
 * <p><b>设计决策：为什么取消要区分原因（而不是统一一个「已取消」）</b></p>
 * <ul>
 *   <li><b>运营分析需要</b>：如果 90% 的取消都是「超时未支付」，
 *       说明支付流程太长或用户意愿不足，应优化引导；若是「运营取消」居多，
 *       说明排期有问题。<b>不区分原因就无法定位问题。</b></li>
 *   <li><b>责任划分需要</b>：用户取消 vs 运营取消 vs 系统风控取消，
 *       在客诉处理时的处理方式完全不同。</li>
 *   <li><b>对账需要</b>：只有「支付失败」和「风控拦截」的取消才需要检查支付流水。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Getter
@RequiredArgsConstructor
public enum CancelReason {

    /**
     * 1 用户主动取消
     */
    USER_CANCEL(1, "用户主动取消"),

    /**
     * 2 超时未支付
     * <p>由延时消息或定时兜底任务触发，是最常见的取消原因。</p>
     */
    TIMEOUT(2, "超时未支付自动关闭"),

    /**
     * 3 运营取消
     * <p>场次下架、场地故障等，通常需要批量退款。</p>
     */
    OPS_CANCEL(3, "运营取消"),

    /**
     * 4 支付失败
     */
    PAY_FAILED(4, "支付失败"),

    /**
     * 5 风控拦截
     */
    RISK_REJECTED(5, "风控拦截"),

    /**
     * 6 系统异常
     * <p>如 Redis 与 DB 库存不一致导致出票失败，需人工介入。</p>
     */
    SYSTEM_ERROR(6, "系统异常");

    /**
     * 原因码（存入数据库 t_reservation_order.cancel_reason）
     */
    private final int code;

    /**
     * 原因描述
     */
    private final String desc;

    /**
     * 根据原因码获取枚举。
     *
     * @param code 原因码
     * @return 取消原因枚举，不存在时返回 null
     */
    public static CancelReason ofNullable(int code) {
        for (CancelReason reason : values()) {
            if (reason.code == code) {
                return reason;
            }
        }
        return null;
    }

    /**
     * 该取消原因是否由系统自动触发（而非人工操作）。
     *
     * @return true 表示系统自动触发
     */
    public boolean isSystemTriggered() {
        return this == TIMEOUT || this == PAY_FAILED || this == SYSTEM_ERROR;
    }
}
