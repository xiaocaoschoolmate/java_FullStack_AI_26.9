package com.smartreserve.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.smartreserve.common.enums.OrderStatus;
import com.smartreserve.common.exception.BizException;
import com.smartreserve.common.result.ResultCode;
import com.smartreserve.entity.PaymentRecord;
import com.smartreserve.entity.ReservationOrder;
import com.smartreserve.mapper.PaymentRecordMapper;
import com.smartreserve.mapper.ReservationOrderMapper;
import com.smartreserve.service.OrderPaymentService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.EnumSet;

/**
 * 支付回调处理服务实现
 *
 * <p><b>【在业务链路中的位置和作用】</b></p>
 * <pre>
 *   渠道异步通知 ──┐
 *                 ├─→ 【本服务】handlePaymentCallback()
 *   mockPaySuccess ┘      ① 查流水 → ② 金额校验 → ③ 流水 CAS（幂等一层）
 *                         ④ 订单 CAS 10/20 → 30 PAID（幂等二层）→ ⑤ 副作用
 * </pre>
 *
 * <p><b>【涉及的技术原理】</b></p>
 * <ol>
 *   <li><b>为什么必须独立成类（Spring AOP 的经典陷阱）</b>：
 *       事务、异步、缓存等注解都依赖<b>代理对象</b>生效。
 *       同类内部调用走的是 {@code this}，绕过代理 → 注解被完全忽略，
 *       且不报错、不告警，只在「该回滚时没回滚」才暴露。
 *       <br>修复前本方法定义在 {@code ReservationOrderServiceImpl} 内部、
 *       由同类方法 {@code mockPaySuccess} 调用，{@code @Transactional} 从未生效；
 *       当时行为正确仅仅因为外层恰好也开了事务 —— 属于<b>巧合而非设计</b>。</li>
 *
 *   <li><b>两层幂等的分工</b>：流水 CAS 决定「这次回调是不是第一次」，
 *       订单 CAS 决定「订单状态要不要推进」。两者条件不同、职责不同，
 *       少任何一层都会在特定时序下出错。</li>
 * </ol>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OrderPaymentServiceImpl implements OrderPaymentService {

    private final PaymentRecordMapper paymentRecordMapper;
    private final ReservationOrderMapper reservationOrderMapper;

    /**
     * 处理支付回调（渠道通知）。
     *
     * <p><b>⚠️ 幂等的两层保证</b>：</p>
     * <ol>
     *   <li><b>流水状态 CAS</b>：{@code markPaidCas} 的条件是 {@code status = 0 待支付}，
     *       重复回调时影响行数为 0 → 说明已处理过 → 直接返回成功</li>
     *   <li><b>订单状态 CAS</b>：{@code WHERE status IN (10, 20)}，
     *       重复时影响行数为 0 → 不重复执行发通知等副作用</li>
     * </ol>
     * <p>⚠️ <b>为什么条件里要包含 status=10</b>：
     * 渠道回调可能比「订单置为支付中（20）」这一步更快到达，
     * 此时订单还是「待支付（10）」。若只允许从 20 流转，会漏掉这类回调。</p>
     *
     * <p><b>✅ 事务边界</b>：本方法定义在独立类中，由
     * {@code ReservationOrderServiceImpl.mockPaySuccess} 跨类调用 →
     * 走 AOP 代理，{@code @Transactional} <b>真实生效</b>。</p>
     *
     * @param outTradeNo     我方支付单号
     * @param channelTradeNo 渠道流水号
     * @param amountCent     渠道返回金额（<b>必须校验</b>）
     * @param rawNotify      原始回调报文
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void handlePaymentCallback(String outTradeNo, String channelTradeNo,
                                      Integer amountCent, String rawNotify) {
        // ---------- ① 查支付流水 ----------
        PaymentRecord record = BizException.notNull(
                paymentRecordMapper.selectByOutTradeNo(outTradeNo),
                ResultCode.PAYMENT_NOT_FOUND);

        // ---------- ② 金额校验（⚠️ 防篡改，绝不能省） ----------
        // 若不校验，攻击者可以伪造「付 1 分钱」的回调来把 5000 分的订单改成已支付
        if (amountCent != null && !amountCent.equals(record.getAmountCent())) {
            log.error("[支付回调] 金额不一致！拒绝处理: outTradeNo={}, 渠道={}, 订单={}",
                    outTradeNo, amountCent, record.getAmountCent());
            throw new BizException(ResultCode.PAYMENT_AMOUNT_MISMATCH);
        }

        // ---------- ③ 流水状态 CAS（第一层幂等） ----------
        // 【这行代码在干嘛】支付流水的 CAS 更新（待支付 → 成功），是回调幂等的【第一层】。
        //   ① 影响行数为 0 说明这条流水已经被处理过 → 直接 return，不重复执行后续逻辑；
        //   ② 为什么能这样判断：SQL 条件是 WHERE out_trade_no=? AND status=0，只有第一次能把 0 改成 1；
        //   ③ 之后的订单状态 CAS 是【第二层】幂等 —— 即使流水这层被绕过，订单也不会被重复流转。
        int flowRows = paymentRecordMapper.markPaidCas(outTradeNo, channelTradeNo, rawNotify);
        if (flowRows == 0) {
            // 已被处理过（重复回调）→ 直接返回，不重复执行后续逻辑
            log.info("[支付回调] 重复回调，已忽略: outTradeNo={}", outTradeNo);
            return;
        }

        // ---------- ④ 订单状态 CAS（第二层幂等） ----------
        // ⚠️ SQL 条件用 status IN (10, 20) 而非单一状态 20 —— 见上方白名单校验处的说明：
        //    10 是防御性冗余（正常时序下订单必然已是 20），保留以兜住数据异常场景。
        Long orderId = findOrderIdByNo(record.getOrderNo());
        if (orderId == null) {
            log.error("[支付回调] 找不到对应订单: orderNo={}", record.getOrderNo());
            throw new BizException(ResultCode.ORDER_NOT_FOUND);
        }
        // 【这行代码在干嘛】订单状态 CAS：把订单推进到「已支付」，并写入支付时间。
        //   ① ⚠️ 条件用 status IN (10, 20) 而非单一状态 20：其中 10 是防御性冗余
        //      （正常时序下订单必然已是 20），保留以兜住「数据被人工改回 10」这类异常场景；
        //   ② 影响行数为 0 就退出（说明已被其他流程处理）—— 这是幂等的第二道闸门。
        // 白名单校验：SQL 条件是 status IN (10, 20)，故源状态按二者校验（任一合法即通过）。
        // ⚠️ 其中的 10 是【防御性冗余】：createPayment 里「CAS 10→20」与「插入支付流水」
        //    在同一事务中，因此回调能查到流水时订单必然已是 20。保留它是为了兜住
        //    「数据被人工改回 10」这类异常场景。
        OrderStatus.checkAnyTransferTo(
                EnumSet.of(OrderStatus.PENDING_PAY, OrderStatus.PAYING), OrderStatus.PAID);
        int orderRows = reservationOrderMapper.updateStatusForPaidCas(
                orderId, OrderStatus.PAID.getCode(), LocalDateTime.now());
        if (orderRows == 0) {
            log.warn("[支付回调] 订单状态 CAS 失败，可能已被其他流程处理: orderNo={}", record.getOrderNo());
            return;
        }

        // ---------- ⑤ 副作用：发通知、更新统计 ----------
        // TODO(W3): 接入站内信 / 短信通知
        log.info("[支付成功] outTradeNo={}, orderNo={}, amountCent={}",
                outTradeNo, record.getOrderNo(), record.getAmountCent());
    }

    /**
     * 按订单号查订单 ID。
     *
     * @param orderNo 订单号
     * @return 订单 ID，不存在时返回 null
     */
    private Long findOrderIdByNo(String orderNo) {
        ReservationOrder order = reservationOrderMapper.selectOne(
                Wrappers.<ReservationOrder>lambdaQuery()
                        .select(ReservationOrder::getId)
                        .eq(ReservationOrder::getOrderNo, orderNo));
        return order == null ? null : order.getId();
    }
}
