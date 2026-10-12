package com.smartreserve.service;

/**
 * 支付回调处理服务  处理支付渠道的异步回调 —— 幂等校验、金额校验、订单状态流转
 *
 * @author smart-reserve
 * @since 1.0.0
 */
public interface OrderPaymentService {

    /**
     * 处理支付回调（渠道通知）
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
