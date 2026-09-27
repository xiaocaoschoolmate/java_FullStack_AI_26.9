package com.smartreserve.common.enums;

import com.smartreserve.common.exception.BizException;
import com.smartreserve.common.result.ResultCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link OrderStatus} 状态机单元测试。
 *
 * <p><b>为什么先测它</b>：预约单的全部并发控制（CAS 的 {@code WHERE status = ?}）
 * 都建立在「状态码取值」与「合法流转白名单」这两个契约上。
 * 这两点被改错，超卖/重复支付类 Bug 不会立刻暴露，只会在压测或对账时出现。</p>
 *
 * <p><b>本测试覆盖</b>：状态码解析、白名单流转、禁止流转、终态不可流转、未支付区间边界。</p>
 *
 * <p>⚠️ 纯单元测试，不依赖 Spring 容器 / MySQL / Redis。</p>
 *
 * @author smart-reserve
 */
@DisplayName("OrderStatus 预约单状态机")
class OrderStatusTest {

    @Nested
    @DisplayName("一、状态码解析")
    class CodeLookup {

        @Test
        @DisplayName("每个状态码都能唯一解析回自身（10 个状态）")
        void everyCodeResolvesToItself() {
            assertThat(OrderStatus.values()).hasSize(10);
            for (OrderStatus status : OrderStatus.values()) {
                assertThat(OrderStatus.of(status.getCode())).isSameAs(status);
            }
        }

        @Test
        @DisplayName("非法状态码 of() 抛业务异常，携带 ORDER_STATUS_ILLEGAL")
        void illegalCodeThrows() {
            assertThatThrownBy(() -> OrderStatus.of(999))
                    .isInstanceOf(BizException.class)
                    .satisfies(e -> assertThat(((BizException) e).getCode())
                            .isEqualTo(ResultCode.ORDER_STATUS_ILLEGAL.getCode()));
        }

        @Test
        @DisplayName("非法状态码 ofNullable() 返回 null 而不抛异常（供脏数据处理使用）")
        void illegalCodeReturnsNullWhenNullable() {
            assertThat(OrderStatus.ofNullable(999)).isNull();
            assertThat(OrderStatus.ofNullable(OrderStatus.PAID.getCode())).isSameAs(OrderStatus.PAID);
        }
    }

    @Nested
    @DisplayName("二、合法流转（白名单内）")
    class AllowedTransitions {

        @ParameterizedTest(name = "{0} → {1} 允许")
        @CsvSource({
                "CREATED,PENDING_PAY",
                "CREATED,EXCEPTION",
                "PENDING_PAY,PAYING",
                "PENDING_PAY,CANCELLED",
                "PENDING_PAY,TIMEOUT_CLOSED",
                "PAYING,PAID",
                "PAYING,PENDING_PAY",
                "PAID,USED",
                "PAID,REFUNDING",
                "REFUNDING,REFUNDED",
                "REFUNDING,PAID"
        })
        void whitelistedTransitionsAreAllowed(OrderStatus from, OrderStatus to) {
            assertThat(from.canTransferTo(to)).as("%s → %s 应在白名单内", from, to).isTrue();
            // checkTransferTo 在合法时不应抛异常
            from.checkTransferTo(to);
        }

        @Test
        @DisplayName("异常状态允许人工流转到任意状态")
        void exceptionStateCanTransferAnywhere() {
            for (OrderStatus target : OrderStatus.values()) {
                assertThat(OrderStatus.EXCEPTION.canTransferTo(target))
                        .as("EXCEPTION → %s 应允许（人工介入）", target)
                        .isTrue();
            }
        }
    }

    @Nested
    @DisplayName("三、禁止流转（白名单外一律拒绝）")
    class DeniedTransitions {

        @ParameterizedTest(name = "{0} → {1} 禁止")
        @CsvSource({
                "CREATED,PAID",
                "CREATED,USED",
                "CREATED,CANCELLED",
                "PENDING_PAY,PAID",
                "PENDING_PAY,USED",
                "PENDING_PAY,REFUNDED",
                "PAID,PENDING_PAY",
                "PAID,CANCELLED",
                "REFUNDED,PAID",
                "USED,REFUNDING"
        })
        void transitionsOutsideWhitelistAreDenied(OrderStatus from, OrderStatus to) {
            assertThat(from.canTransferTo(to)).as("%s → %s 应被拒绝", from, to).isFalse();
            assertThatThrownBy(() -> from.checkTransferTo(to))
                    .isInstanceOf(BizException.class)
                    .satisfies(e -> assertThat(((BizException) e).getCode())
                            .isEqualTo(ResultCode.ORDER_STATUS_TRANSFER_DENIED.getCode()));
        }

        @Test
        @DisplayName("目标状态为 null 时拒绝（防御空指针与脏调用）")
        void nullTargetIsDenied() {
            assertThat(OrderStatus.CREATED.canTransferTo(null)).isFalse();
        }

        @ParameterizedTest(name = "终态 {0} 不可再流转到任何状态")
        @EnumSource(value = OrderStatus.class, names = {"USED", "CANCELLED", "TIMEOUT_CLOSED", "REFUNDED"})
        void finalStatesCannotTransferAnywhere(OrderStatus terminal) {
            assertThat(terminal.isFinal()).isTrue();
            assertThat(terminal.allowedTargets()).isEmpty();
            for (OrderStatus target : OrderStatus.values()) {
                assertThat(terminal.canTransferTo(target))
                        .as("终态 %s 不应能流转到 %s", terminal, target)
                        .isFalse();
            }
        }
    }

    @Nested
    @DisplayName("四、未支付区间（「区间化数字码」的核心收益）")
    class UnpaidRange {

        @ParameterizedTest(name = "{0} 属于未支付")
        @EnumSource(value = OrderStatus.class, names = {"PENDING_PAY", "PAYING"})
        void unpaidStatesAreDetected(OrderStatus status) {
            assertThat(status.isUnpaid()).isTrue();
        }

        @Test
        @DisplayName("非未支付状态不应被误判")
        void nonUnpaidStatesAreRejected() {
            assertThat(OrderStatus.CREATED.isUnpaid()).isFalse();
            assertThat(OrderStatus.PAID.isUnpaid()).isFalse();
            assertThat(OrderStatus.USED.isUnpaid()).isFalse();
            assertThat(OrderStatus.REFUNDED.isUnpaid()).isFalse();
        }

        @Test
        @DisplayName("所有未支付状态码都落在 [下界, 上界] 闭区间内")
        void unpaidCodesFallInsideBounds() {
            int lower = OrderStatus.unpaidStatusCodeLowerBound();
            int upper = OrderStatus.unpaidStatusCodeUpperBound();

            assertThat(lower).isEqualTo(OrderStatus.PENDING_PAY.getCode());
            assertThat(upper).isEqualTo(OrderStatus.PAYING.getCode());

            for (OrderStatus status : OrderStatus.values()) {
                if (status.isUnpaid()) {
                    assertThat(status.getCode())
                            .as("未支付状态 %s 的码值应在 [%d, %d] 内", status, lower, upper)
                            .isBetween(lower, upper);
                }
            }
            // ⚠️ 实测边界提醒：PENDING_PAY=10、PAYING=20，两码相差 10 而非 1。
            //    因此 SQL 若写成 `status BETWEEN 10 AND 19` 会漏掉 PAYING(20)，
            //    必须写成 `status IN (10, 20)` 或 `BETWEEN 10 AND 20`。
            //    这与 OrderStatus 类注释中的「BETWEEN 10 AND 19」表述不一致，已在文档中记录。
            assertThat(upper - lower).isEqualTo(10);
        }
    }
}