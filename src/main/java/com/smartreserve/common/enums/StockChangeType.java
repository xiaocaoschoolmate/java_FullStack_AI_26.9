package com.smartreserve.common.enums;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.util.Arrays;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 库存变更类型枚举
 *
 * <p><b>职责</b>：描述 {@code t_stock_flow} 中一条流水的性质，
 * 让业务代码不必再手写 {@code 3} / {@code 4} 这类魔法数字。</p>
 *
 * <p><b>⚠️ 关键设计决策：为什么 Redis 操作与 DB 操作要分开记录</b></p>
 * <ul>
 *   <li><b>两条链路的语义不同</b>：
 *       Redis 侧的 {@code 1/2} 是「预扣 / 释放」——瞬时占用，可能回滚；
 *       DB 侧的 {@code 3/4} 是「实扣 / 回补」——落库即事实，是最终账目。</li>
 *   <li><b>对账断言只认 3/4</b>：
 *       {@code StockReconcileTask} 的断言是
 *       {@code SUM(change_type=3) - SUM(change_type=4) == t_ticket_type.sold_stock}。
 *       因为 {@code sold_stock} 是 DB 侧的概念，只有 DB 侧的流水能与它配平。</li>
 *   <li>⚠️ <b>1/2 目前不落库</b>：Redis 预扣发生在抢票的<b>同步热点路径</b>上，
 *       是全系统压力最大的地方。若在此处写 DB 流水，等于把「Redis 预扣避免碰 DB 热点行」
 *       的设计初衷完全抵消。因此 {@code 1/2} 仅作为语义定义保留，实际不写库。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Getter
@RequiredArgsConstructor
public enum StockChangeType {

    /**
     * 1 预扣 —— Redis 库存扣减（抢票同步路径，⚠️ 不落库）。
     */
    REDIS_DEDUCT(1, "预扣"),

    /**
     * 2 释放 —— Redis 库存回补（取消/超时释放，⚠️ 不落库）。
     */
    REDIS_RELEASE(2, "释放"),

    /**
     * 3 扣减 —— DB 库存实扣（异步出票时执行，落库）。
     */
    DB_DEDUCT(3, "扣减"),

    /**
     * 4 回补 —— DB 库存回补（取消/超时/退款时执行，落库）。
     */
    DB_ROLLBACK(4, "回补");

    /**
     * 类型码（存入数据库 {@code t_stock_flow.change_type}）
     */
    private final int code;

    /**
     * 类型描述
     */
    private final String desc;

    /**
     * 类型码 → 枚举 的 O(1) 查找缓存
     */
    private static final Map<Integer, StockChangeType> CODE_CACHE =
            Arrays.stream(values()).collect(Collectors.toUnmodifiableMap(StockChangeType::getCode, Function.identity()));

    /**
     * 根据类型码获取枚举。
     *
     * @param code 类型码
     * @return 库存变更类型，不存在时返回 null
     */
    public static StockChangeType ofNullable(int code) {
        return CODE_CACHE.get(code);
    }
}
