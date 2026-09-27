package com.smartreserve.common.enums;

import com.smartreserve.common.exception.BizException;
import com.smartreserve.common.result.ResultCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.util.Arrays;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 场次状态枚举
 *
 * <p><b>职责</b>：描述场次从「草稿」到「结束」的完整生命周期。</p>
 *
 * <p><b>状态流转图</b></p>
 * <pre>
 *   0 草稿 ──提交──▶ 10 待发布 ──审核通过──▶ 20 已发布
 *                                            │
 *                                     到达放票时间（定时任务）
 *                                            ▼
 *                                        30 放票中
 *                                       ╱         ╲
 *                             库存售罄 ╱             ╲ 到达结束时间
 *                                    ▼               ▼
 *                                40 已售罄        50 已结束
 *
 *   任意非终态 ──运营下架──▶ 60 已下架
 * </pre>
 *
 * <p><b>设计决策：为什么「已下架」是独立状态而不是删除</b></p>
 * <ul>
 *   <li>场次下架后，已产生的预约单仍需继续走完流程（支付、核销）。
 *       若物理删除场次，历史订单会变成「孤儿数据」，无法追溯。</li>
 *   <li>因此采用「逻辑删除 + 状态置为已下架」：
 *       运营侧看不到该场次，但数据仍在，历史订单可正常关联查询。</li>
 *   <li>判断标准：<b>凡是被其他业务引用的实体，都不能物理删除。</b></li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：{@code Map.of} 不可变集合 + 静态缓存实现 O(1) 反查；
 * {@code Collectors.toUnmodifiableMap} 会在遇到重复 key 时直接抛异常，
 * 等于给「状态码写重」加了一道编译期之外的保护。</p>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Getter
@RequiredArgsConstructor
public enum SessionStatus {

    /**
     * 0 草稿 —— 运营正在编辑，未提交，不可见。
     */
    DRAFT(0, "草稿"),

    /**
     * 10 待发布 —— 已提交，等待审核（可选流程）。
     */
    PENDING_PUBLISH(10, "待发布"),

    /**
     * 20 已发布 —— 对外可见，但尚未到放票时间（用户可看详情，不能预约）。
     */
    PUBLISHED(20, "已发布"),

    /**
     * 30 放票中 —— 已到放票时间，库存已预热到 Redis，可正常预约。
     * <p>⚠️ 只有该状态下才允许预扣库存。</p>
     */
    ON_SALE(30, "放票中"),

    /**
     * 40 已售罄 —— 库存归零（可由库存扣减到 0 时自动置位）。
     */
    SOLD_OUT(40, "已售罄"),

    /**
     * 50 已结束 —— 场次时间已过，终态。
     */
    FINISHED(50, "已结束"),

    /**
     * 60 已下架 —— 运营手动下架，终态。
     */
    OFFLINE(60, "已下架");

    /**
     * 状态码（存入数据库 t_session.status）
     */
    private final int code;

    /**
     * 状态描述
     */
    private final String desc;

    /**
     * 状态码 → 枚举 的 O(1) 查找缓存（必须声明在枚举常量之后）
     */
    private static final Map<Integer, SessionStatus> CODE_CACHE =
            Arrays.stream(values()).collect(Collectors.toUnmodifiableMap(SessionStatus::getCode, Function.identity()));

    /**
     * 根据状态码获取枚举。
     *
     * @param code 状态码
     * @return 场次状态枚举
     * @throws BizException 状态码非法时抛出
     */
    public static SessionStatus of(int code) {
        SessionStatus status = CODE_CACHE.get(code);
        if (status == null) {
            throw new BizException(ResultCode.SESSION_STATUS_ILLEGAL, "非法的场次状态码: " + code);
        }
        return status;
    }

    /**
     * 根据状态码获取枚举，非法时返回 null（不抛异常）。
     *
     * <p><b>为什么需要这个方法（而不是统一用 {@link #of(int)}）</b>：
     * {@code of()} 在遇到非法值时抛异常，适合「必须校验」的场景（如状态流转前的校验）；
     * 而 VO 转换、历史数据展示等场景<b>不应该因为一条脏数据就让整个接口失败</b> ——
     * 此时返回 null，由调用方决定展示为「未知」即可。</p>
     *
     * @param code 状态码
     * @return 场次状态枚举，不存在时返回 null
     */
    public static SessionStatus ofNullable(int code) {
        return CODE_CACHE.get(code);
    }

    /**
     * 判断场次当前是否允许被预约。
     *
     * <p><b>为什么把「是否可预约」的判断放在枚举里，而不是散落在 Service</b>：
     * 该判断会被「C端预约接口」「候补递补」「运营代下单」三处调用，
     * 放在枚举里保证三处逻辑永远一致，不会出现「某处漏改」的经典 bug。</p>
     *
     * @return true 表示允许预约
     */
    public boolean canReserve() {
        return this == ON_SALE;
    }

    /**
     * 判断是否为终态。
     *
     * @return true 表示终态
     */
    public boolean isFinal() {
        return this == FINISHED || this == OFFLINE;
    }

    /**
     * 判断场次是否对 C 端可见。
     *
     * @return true 表示可见
     */
    public boolean isVisibleToClient() {
        return this == PUBLISHED || this == ON_SALE || this == SOLD_OUT;
    }
}
