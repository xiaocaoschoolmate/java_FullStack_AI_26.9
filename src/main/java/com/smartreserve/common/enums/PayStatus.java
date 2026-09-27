package com.smartreserve.common.enums;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.util.Arrays;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 支付流水状态枚举
 *
 * <p><b>职责</b>：描述一次「支付尝试」的结果。</p>
 *
 * <p><b>⚠️ 关键设计决策：为什么支付状态要独立于订单状态</b></p>
 * <ul>
 *   <li><b>职责不同</b>：订单状态是「业务状态」（这笔预约成不成立），
 *       支付状态是「资金状态」（这笔钱收没收到）。二者不是一一对应关系：
 *       一个订单可能有多条支付流水（失败后重试），
 *       一条支付流水也可能对应退款（同一笔钱先收后退）。</li>
 *   <li><b>幂等的物理载体</b>：{@code t_payment_record.uk_out_trade_no} 唯一索引
 *       是支付回调幂等的最可靠手段 —— 重复回调插入失败即视为已处理。
 *       若把支付信息塞进订单表，就没有这个「插入失败」的信号可用。</li>
 *   <li><b>可审计</b>：资金相关的每一次尝试都必须留痕（含原始回调报文
 *       {@code raw_notify}），出纠纷时可作为证据。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Getter
@RequiredArgsConstructor
public enum PayStatus {

    /**
     * 0 待支付 —— 流水已创建，尚未收到渠道结果。
     */
    PENDING(0, "待支付"),

    /**
     * 1 成功 —— 渠道确认收款。
     */
    SUCCESS(1, "支付成功"),

    /**
     * 2 失败 —— 渠道返回失败，允许用户重新发起（会新建一条流水）。
     */
    FAILED(2, "支付失败"),

    /**
     * 3 已退款 —— 该笔资金已退回用户。
     */
    REFUNDED(3, "已退款");

    /**
     * 状态码（存入数据库 t_payment_record.status）
     */
    private final int code;

    /**
     * 状态描述
     */
    private final String desc;

    /**
     * 状态码 → 枚举 的 O(1) 查找缓存
     */
    private static final Map<Integer, PayStatus> CODE_CACHE =
            Arrays.stream(values()).collect(Collectors.toUnmodifiableMap(PayStatus::getCode, Function.identity()));

    /**
     * 根据状态码获取枚举。
     *
     * @param code 状态码
     * @return 支付状态枚举，不存在时返回 null
     */
    public static PayStatus ofNullable(int code) {
        return CODE_CACHE.get(code);
    }

    /**
     * 是否为终态（成功后不再变更，除非退款）。
     *
     * @return true 表示终态
     */
    public boolean isFinal() {
        return this == SUCCESS || this == REFUNDED;
    }
}
