package com.smartreserve.common.enums;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * 支付渠道枚举
 *
 * <p><b>职责</b>：标识支付流水的来源渠道，决定回调验签方式与退款接口。</p>
 *
 * <p><b>设计决策：为什么学习项目也要保留「渠道」抽象</b></p>
 * <ul>
 *   <li>面试时「如何设计可扩展的支付模块」是高频问题。
 *       保留渠道维度 + {@code PayChannelService} 策略接口，
 *       就能讲清「新增一个支付渠道只需实现一个接口 + 注册一个枚举」。</li>
 *   <li>学习项目用 {@link #MOCK} 渠道模拟真实支付的全部流程
 *       （下单 → 回调 → 幂等 → 对账），<b>不影响讲清楚任何技术决策</b>，
 *       却省掉了对接真实 SDK 的成本。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Getter
@RequiredArgsConstructor
public enum PayChannel {

    /**
     * 1 微信支付
     */
    WECHAT(1, "微信支付"),

    /**
     * 2 支付宝
     */
    ALIPAY(2, "支付宝"),

    /**
     * 3 模拟支付（学习项目用）
     * <p>⚠️ 生产环境必须通过 {@code biz.reservation.mock-payment-enabled=false} 关闭，
     * 否则会造成「未真实付款却出票」。</p>
     */
    MOCK(3, "模拟支付");

    /**
     * 渠道码（存入数据库 t_payment_record.channel）
     */
    private final int code;

    /**
     * 渠道描述
     */
    private final String desc;

    /**
     * 根据渠道码获取枚举。
     *
     * @param code 渠道码
     * @return 支付渠道枚举，不存在时返回 null
     */
    public static PayChannel ofNullable(int code) {
        for (PayChannel channel : values()) {
            if (channel.code == code) {
                return channel;
            }
        }
        return null;
    }
}
