package com.smartreserve.service;

/**
 * 支付回调处理服务
 *
 * <p><b>职责</b>：处理支付渠道的异步回调 —— 幂等校验、金额校验、订单状态流转。</p>
 *
 * <p><b>为什么必须独立成类</b>：{@code @Transactional} 依赖 Spring AOP 代理生效，
 * 而<b>同类内部调用（{@code this.xxx()}）不经过代理对象</b>，事务注解会被静默忽略
 * （不报错、不告警）。本方法原先定义在 {@code ReservationOrderServiceImpl} 内部、
 * 由同类方法 {@code mockPaySuccess} 调用，注解<b>从未生效</b>；
 * 抽到独立类后改为跨类调用，事务真正生效。</p>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
public interface OrderPaymentService {

    /**
     * 处理支付回调（渠道通知）。
     *
     * <p><b>幂等的两层保证</b>：
     * ① 支付流水状态 CAS（{@code markPaidCas}，条件 {@code status = 0}）；
     * ② 订单状态 CAS（条件 {@code status IN (10, 20)}）。</p>
     *
     * @param outTradeNo     我方支付单号
     * @param channelTradeNo 渠道流水号
     * @param amountCent     渠道返回金额（<b>必须校验</b>）
     * @param rawNotify      原始回调报文
     */
    void handlePaymentCallback(String outTradeNo, String channelTradeNo,
                               Integer amountCent, String rawNotify);
}
