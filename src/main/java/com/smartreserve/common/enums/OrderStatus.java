package com.smartreserve.common.enums;

import com.smartreserve.common.exception.BizException;
import com.smartreserve.common.result.ResultCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 预约单状态枚举（核心状态机）
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Getter
@RequiredArgsConstructor
public enum OrderStatus {

    /**
     * 0 已受理 —— Redis 预扣成功，等待异步出票
     */
    CREATED(0, "已受理"),

    /**
     * 10 待支付 —— 出票完成，等待用户支付（15 分钟倒计时）。
     */
    PENDING_PAY(10, "待支付"),

    /**
     * 20 支付中 —— 已发起支付，等待渠道回调
     */
    PAYING(20, "支付中"),

    /**
     * 30 已支付 —— 支付成功，等待现场核销。
     */
    PAID(30, "已支付"),

    /**
     * 40 已核销 —— 业务终结态。
     */
    USED(40, "已核销"),

    /**
     * 50 已取消 —— 用户主动取消，终态。
     */
    CANCELLED(50, "已取消"),

    /**
     * 60 超时关闭 —— 15 分钟未支付自动关闭，终态。
     */
    TIMEOUT_CLOSED(60, "超时关闭"),

    /**
     * 70 退款中 —— 已发起退款，等待渠道结果
     */
    REFUNDING(70, "退款中"),

    /**
     * 80 已退款 —— 终态。
     */
    REFUNDED(80, "已退款"),

    /**
     * 90 异常处理中 —— 需人工介入（库存不一致、MQ 死信等）
     */
    EXCEPTION(90, "异常处理中");

    /**
     * 状态码（存入数据库 t_reservation_order.status）
     */
    private final int code;

    /**
     * 状态描述（用于日志与运营后台展示）
     */
    private final String desc;

    //  状态机白名单 —— 唯一定义「合法流转」的地方

    /**
     * 合法流转白名单
     */
    private static final Map<OrderStatus, Set<OrderStatus>> ALLOWED_TRANSITIONS = Map.of(
            // 0 已受理：出票成功 → 待支付；出票失败 → 异常
            CREATED, EnumSet.of(PENDING_PAY, EXCEPTION),

            // 10 待支付：发起支付 → 支付中；用户取消 → 已取消；超时 → 超时关闭
            // ⚠️ 不含 PAID：业务上必须先经过「支付中(20)」。
            //    （ReservationOrderMapper.updateStatusForPaidCas 的条件是 status IN (10,20)，
            //      其中的 10 是防御性冗余 —— 见 OrderPaymentServiceImpl 的说明）
            PENDING_PAY, EnumSet.of(PAYING, CANCELLED, TIMEOUT_CLOSED),

            // 20 支付中：回调成功 → 已支付；回调失败 → 退回待支付（倒计时不重置）
            PAYING, EnumSet.of(PAID, PENDING_PAY),

            // 30 已支付：核销 → 已核销；申请退款 → 退款中
            PAID, EnumSet.of(USED, REFUNDING),

            // 70 退款中：渠道成功 → 已退款；渠道失败 → 退回已支付
            REFUNDING, EnumSet.of(REFUNDED, PAID),

            // 90 异常：仅允许人工介入，可流转到任意状态（由运营确认后决定）
            EXCEPTION, EnumSet.allOf(OrderStatus.class),

            // ---------- 以下为终态，不允许再流转 ----------
            USED, EnumSet.noneOf(OrderStatus.class),
            CANCELLED, EnumSet.noneOf(OrderStatus.class),
            TIMEOUT_CLOSED, EnumSet.noneOf(OrderStatus.class),
            REFUNDED, EnumSet.noneOf(OrderStatus.class)
    );

    /**
     * 状态码 → 枚举 的 O(1) 查找缓存
     */
    private static final Map<Integer, OrderStatus> CODE_CACHE =
            Arrays.stream(values()).collect(Collectors.toUnmodifiableMap(OrderStatus::getCode, Function.identity()));

    /**
     * 终态集合。终态不可再流转，用于快速判断。
     */
    private static final Set<OrderStatus> FINAL_STATUSES =
            Collections.unmodifiableSet(EnumSet.of(USED, CANCELLED, TIMEOUT_CLOSED, REFUNDED));

    /**
     * 未支付类状态集合
     */
    private static final Set<OrderStatus> UNPAID_STATUSES =
            Collections.unmodifiableSet(EnumSet.of(PENDING_PAY, PAYING));

    //  查询与校验方法

    /**
     * 根据状态码获取枚举（O(1)）。
     *
     * @param code 状态码
     * @return 状态枚举
     * @throws BizException 状态码非法时抛出（说明数据被脏写或代码有 bug）
     */
    public static OrderStatus of(int code) {
        OrderStatus status = CODE_CACHE.get(code);
        if (status == null) {
            throw new BizException(ResultCode.ORDER_STATUS_ILLEGAL, "非法的订单状态码: " + code);
        }
        return status;
    }

    /**
     * 根据状态码获取枚举，非法时返回 null（不抛异常）
     *
     * @param code 状态码
     * @return 状态枚举，不存在时返回 null
     */
    public static OrderStatus ofNullable(int code) {
        return CODE_CACHE.get(code);
    }

    /**
     * 是否为终态。
     *
     * @return true 表示终态，不可再流转
     */
    public boolean isFinal() {
        return FINAL_STATUSES.contains(this);
    }

    /**
     * 是否为未支付类状态。
     *
     * @return true 表示尚未完成支付
     */
    public boolean isUnpaid() {
        return UNPAID_STATUSES.contains(this);
    }

    /**
     * 校验流转是否合法，非法则抛异常
     *
     * @param target 目标状态
     * @throws BizException 流转非法时抛出
     */
    public void checkTransferTo(OrderStatus target) {
        if (!canTransferTo(target)) {
            throw new BizException(ResultCode.ORDER_STATUS_TRANSFER_DENIED,
                    String.format("订单状态不允许从 [%s] 流转到 [%s]", this.desc, target.getDesc()));
        }
    }

    /**
     * 判断能否流转到目标状态（不抛异常，供业务分支判断使用）。
     *
     * @param target 目标状态
     * @return true 表示允许流转
     */
    public boolean canTransferTo(OrderStatus target) {
        if (target == null) {
            return false;
        }
        return ALLOWED_TRANSITIONS.getOrDefault(this, Collections.emptySet()).contains(target);
    }

    /**
     * 校验「源状态集合 → 目标状态」是否合法（任一源状态允许即可），非法则抛异常。
     *
     * <p><b>用于「源状态不确定」的场景</b>，典型如支付回调：
     * 它的 SQL 条件是 {@code status IN (10, 20)} ——
     * 因为渠道回调可能比「订单置为支付中（20）」这一步更快到达，
     * 此时订单还停在「待支付（10）」。</p>
     *
     * @param fromStatuses 可能的源状态集合
     * @param target       目标状态
     * @throws BizException 集合中没有任何状态允许流转到目标时抛出
     */
    public static void checkAnyTransferTo(Set<OrderStatus> fromStatuses, OrderStatus target) {
        boolean allowed = fromStatuses.stream().anyMatch(s -> s.canTransferTo(target));
        if (!allowed) {
            throw new BizException(ResultCode.ORDER_STATUS_TRANSFER_DENIED,
                    String.format("订单状态不允许从 %s 流转到 [%s]",
                            fromStatuses, target.getDesc()));
        }
    }

    /**
     * 获取当前状态允许流转到的所有目标状态。
     *
     * @return 不可变的目标状态集合
     */
    public Set<OrderStatus> allowedTargets() {
        return Collections.unmodifiableSet(
                ALLOWED_TRANSITIONS.getOrDefault(this, Collections.emptySet()));
    }

    /**
     * 获取「未支付类」状态码的最小值，用于生成 SQL 区间条件
     *
     * @return 未支付状态码下界（含）
     */
    public static int unpaidStatusCodeLowerBound() {
        return PENDING_PAY.getCode();
    }

    /**
     * 获取「未支付类」状态码的最大值。
     *
     * @return 未支付状态码上界（含）
     */
    public static int unpaidStatusCodeUpperBound() {
        return PAYING.getCode();
    }
}
