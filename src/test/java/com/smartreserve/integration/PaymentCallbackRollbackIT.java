package com.smartreserve.integration;

import com.smartreserve.common.exception.BizException;
import com.smartreserve.entity.PaymentRecord;
import com.smartreserve.mapper.PaymentRecordMapper;
import com.smartreserve.service.OrderPaymentService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 集成测试：<b>支付回调的事务回滚</b>（对应 README 缺口 #9，同时固化 #20 的修复）
 *
 * <p><b>【为什么需要这个测试】</b>：
 * 缺口 #20 修的是「{@code handlePaymentCallback} 的 {@code @Transactional} 从未生效」
 * —— 原因是同类内部调用（{@code this.xxx()}）绕过了 AOP 代理。
 * 修完之后必须有个测试<b>锁住这个行为</b>，否则将来谁把它挪回同类内部调用，
 * 问题会静默回归（不报错、不告警，只在极端场景下丢数据）。</p>
 *
 * <p><b>【怎么构造「能观察回滚」的场景】</b></p>
 * <pre>
 *   ① 插一条支付流水：status=0（待支付）、order_no 指向一个【不存在的订单】
 *   ② 调 handlePaymentCallback：
 *        - 查流水          ✅ 成功
 *        - 金额校验        ✅ 通过（传与流水一致的金额）
 *        - 流水状态 CAS    ✅ 成功（status 0 → 1，这一步【写了 DB】）
 *        - 查订单 ID       ❌ 订单不存在 → 抛 ORDER_NOT_FOUND
 *   ③ 断言：流水 status 仍然 = 0
 *        → 说明第 ③ 步的写入被【回滚】了
 *        → 若 @Transactional 失效，status 会停在 1（脏数据）
 * </pre>
 *
 * <p><b>【为什么这个测试无法用 Mockito 替代】</b>：
 * 单测里没有代理、没有事务管理器，回滚这件事根本不存在 ——
 * 替身只能验证「抛了异常」，验证不了「抛异常之后数据没被写坏」。</p>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@SpringBootTest
@ActiveProfiles("dev")
@DisplayName("集成测试-支付回调事务回滚")
class PaymentCallbackRollbackIT {

    @Autowired
    private OrderPaymentService orderPaymentService;
    @Autowired
    private PaymentRecordMapper paymentRecordMapper;

    private static final long RECORD_ID = 9000000000000000021L;
    private static final String OUT_TRADE_NO = "IT-ROLLBACK-TX-0001";
    /** 指向一个不存在的订单 —— 用来在「流水 CAS 已写库」之后触发异常 */
    private static final String NON_EXISTENT_ORDER_NO = "IT-NO-SUCH-ORDER-9999";
    private static final int AMOUNT_CENT = 10000;

    @BeforeEach
    void setUp() {
        cleanup();
        PaymentRecord record = new PaymentRecord();
        record.setId(RECORD_ID);
        record.setOutTradeNo(OUT_TRADE_NO);
        record.setOrderNo(NON_EXISTENT_ORDER_NO);
        record.setChannel(3);
        record.setAmountCent(AMOUNT_CENT);
        record.setStatus(0);
        paymentRecordMapper.insert(record);
    }

    @AfterEach
    void tearDown() {
        cleanup();
    }

    private void cleanup() {
        paymentRecordMapper.deleteById(RECORD_ID);
    }

    @Test
    @DisplayName("回调处理中抛异常 → 流水状态 CAS 必须被回滚（status 保持 0）")
    void shouldRollbackFlowCasWhenOrderNotFound() {
        PaymentRecord before = paymentRecordMapper.selectById(RECORD_ID);
        assertThat(before.getStatus()).as("前置条件：流水初始为「待支付」").isEqualTo(0);

        // 触发：金额一致 → 流水 CAS 会成功写库 → 随后因订单不存在而抛异常
        assertThatThrownBy(() -> orderPaymentService.handlePaymentCallback(
                OUT_TRADE_NO, "IT-CHANNEL-TX-1", AMOUNT_CENT, "{\"it\":true}"))
                .as("订单不存在时应抛业务异常")
                .isInstanceOf(BizException.class);

        PaymentRecord after = paymentRecordMapper.selectById(RECORD_ID);

        System.out.printf("[事务回滚] 回调后流水状态=%d, channelTradeNo=%s%n",
                after.getStatus(), after.getChannelTradeNo());

        // ---------- 核心断言 ----------
        assertThat(after.getStatus())
                .as("⚠️ 关键：流水状态必须仍是 0 —— 说明 CAS 写入被回滚；"
                        + "若为 1，说明 @Transactional 失效（缺口 #20 回归）")
                .isEqualTo(0);

        assertThat(after.getChannelTradeNo())
                .as("渠道流水号也不应被写入（同一事务内的修改应一起回滚）")
                .isNull();
    }
}
