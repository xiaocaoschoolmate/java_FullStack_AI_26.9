package com.smartreserve.common.enums;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.util.Arrays;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 候补记录状态枚举
 *
 * <p><b>职责</b>：描述用户在候补队列中的生命周期。</p>
 *
 * <p><b>状态流转图</b></p>
 * <pre>
 *   1 排队中 ──库存回补，被选中──▶ 2 已递补待支付
 *      │                              │
 *      │                     5 分钟内支付
 *      │                              ▼
 *      │                          3 已成功
 *      │
 *      └──递补后 5 分钟未支付──▶ 4 已过期（顺延下一位）
 *
 *   任意状态 ──用户主动退出──▶ 5 已放弃
 * </pre>
 *
 * <p><b>设计决策：为什么候补要落库而不是只放 Redis ZSet</b></p>
 * <ul>
 *   <li><b>Redis 负责「快」</b>：{@code ZADD}/{@code ZPOPMIN} 是 O(logN)，
 *       递补时取队首用户只需一次原子操作。</li>
 *   <li><b>DB 负责「稳」</b>：Redis 可能因主从切换、内存淘汰、误操作丢数据。
 *       候补记录承载着「用户的期待」，丢失会引发投诉，必须持久化。</li>
 *   <li><b>双写策略</b>：DB 落库成功后再写 Redis；
 *       若 Redis 写失败，由对账任务从 DB 重建 ZSet。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Getter
@RequiredArgsConstructor
public enum WaitlistStatus {

    /**
     * 1 排队中 —— 在队列中等待库存释放。
     */
    WAITING(1, "排队中"),

    /**
     * 2 已递补待支付 —— 已为其预留名额，等待支付（5 分钟时限）。
     * <p>⚠️ 此时库存已被「预扣」，若用户不支付，必须释放并顺延。</p>
     */
    PROMOTED(2, "已递补待支付"),

    /**
     * 3 已成功 —— 递补后完成支付，终态。
     */
    SUCCEEDED(3, "已成功"),

    /**
     * 4 已过期 —— 递补后超时未支付，名额顺延给下一位，终态。
     */
    EXPIRED(4, "已过期"),

    /**
     * 5 已放弃 —— 用户主动退出候补，终态。
     */
    ABANDONED(5, "已放弃");

    /**
     * 状态码（存入数据库 t_waitlist.status）
     */
    private final int code;

    /**
     * 状态描述
     */
    private final String desc;

    /**
     * 状态码 → 枚举 的 O(1) 查找缓存
     */
    private static final Map<Integer, WaitlistStatus> CODE_CACHE =
            Arrays.stream(values()).collect(Collectors.toUnmodifiableMap(WaitlistStatus::getCode, Function.identity()));

    /**
     * 根据状态码获取枚举。
     *
     * @param code 状态码
     * @return 候补状态枚举，不存在时返回 null
     */
    public static WaitlistStatus ofNullable(int code) {
        return CODE_CACHE.get(code);
    }

    /**
     * 是否为「仍在队列中」的活跃状态。
     *
     * @return true 表示活跃
     */
    public boolean isActive() {
        return this == WAITING || this == PROMOTED;
    }
}
