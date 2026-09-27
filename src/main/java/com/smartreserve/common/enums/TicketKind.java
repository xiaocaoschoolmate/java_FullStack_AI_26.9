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
 * 票种类型枚举
 *
 * <p><b>职责</b>：标识票种所属的「类型族」，决定该票种使用哪一套
 * 价格计算、下单校验与退款策略。</p>
 *
 * <p><b>与 {@code TicketSpec}（Sealed Interface）的分工 —— 重要设计决策</b></p>
 * <table border="1">
 *   <tr><th>维度</th><th>本枚举（ticket_kind）</th><th>TicketSpec（spec_json）</th></tr>
 *   <tr><td>存储位置</td><td>DB 独立列（tinyint）</td><td>DB JSON 列</td></tr>
 *   <tr><td>作用</td><td><b>查询与索引</b>：WHERE ticket_kind = 3</td><td><b>行为与数据</b>：承载差异化字段与策略方法</td></tr>
 *   <tr><td>是否可索引</td><td>✅ 可建索引、可范围查询</td><td>❌ JSON 列索引代价高</td></tr>
 *   <tr><td>能否承载行为</td><td>❌ 枚举无法表达「可退票必须有截止时间」这类约束</td><td>✅ 用 Record 承载字段 + 多态实现策略</td></tr>
 * </table>
 * <p><b>结论：查询走列，行为走 JSON。</b>这是「关系型存储 + 面向对象建模」的标准折中。</p>
 *
 * <p><b>为什么不直接用枚举 + 一堆字段（对比方案）</b></p>
 * <ul>
 *   <li>枚举的字段是所有票种的<b>并集</b>：免费票没有 refundDeadlineHours，
 *       会员票才有 minMemberLevel —— 必然产生大量 null。</li>
 *   <li>无法表达「可退票必须有截止时间」这种约束：编译器帮不上忙。</li>
 *   <li>无法承载行为：价格计算、下单校验的差异只能写成 {@code if (kind == X) ... else if ...}，
 *       新增票种时要改多处，容易漏。</li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：{@code Collectors.toUnmodifiableMap} 遇重复 key 直接抛异常，
 * 相当于给「枚举 code 写重」加了一道运行时保护。</p>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Getter
@RequiredArgsConstructor
public enum TicketKind {

    /**
     * 1 免费票 —— 价格为 0，需实名，限 1 张/人。
     * <p>典型场景：公益体检、社区疫苗。</p>
     */
    FREE(1, "免费票"),

    /**
     * 2 普通付费票 —— 固定价，不可退。
     */
    PAID(2, "普通付费票"),

    /**
     * 3 可退票 —— 固定价，场次开始前 N 小时可退。
     * <p>差异字段：{@code refundDeadlineHours}。</p>
     */
    REFUNDABLE(3, "可退票"),

    /**
     * 4 会员专享票 —— 折扣价，需达到指定会员等级。
     * <p>差异字段：{@code minMemberLevel}。</p>
     */
    MEMBER_ONLY(4, "会员专享票"),

    /**
     * 5 凭证兑换票 —— 价格为 0，需校验凭证码有效性。
     * <p>差异字段：{@code requiredVoucherPrefix}。</p>
     */
    VOUCHER(5, "凭证兑换票");

    /**
     * 类型码（存入数据库 t_ticket_type.ticket_kind）
     */
    private final int code;

    /**
     * 类型描述
     */
    private final String desc;

    /**
     * 类型码 → 枚举 的 O(1) 查找缓存（必须声明在枚举常量之后）
     */
    private static final Map<Integer, TicketKind> CODE_CACHE =
            Arrays.stream(values()).collect(Collectors.toUnmodifiableMap(TicketKind::getCode, Function.identity()));

    /**
     * 根据类型码获取枚举。
     *
     * @param code 类型码
     * @return 票种类型枚举
     * @throws BizException 类型码非法时抛出
     */
    public static TicketKind of(int code) {
        TicketKind kind = CODE_CACHE.get(code);
        if (kind == null) {
            throw new BizException(ResultCode.TICKET_SPEC_INVALID, "非法的票种类型码: " + code);
        }
        return kind;
    }

    /**
     * 根据类型码获取枚举，非法时返回 null（不抛异常）。
     *
     * <p><b>为什么需要这个方法</b>：VO 转换、历史数据展示等场景
     * 不应因为一条脏数据就让整个接口失败。此时返回 null，
     * 由调用方决定展示为「未知」即可。</p>
     *
     * @param code 类型码
     * @return 票种类型枚举，不存在时返回 null
     */
    public static TicketKind ofNullable(int code) {
        return CODE_CACHE.get(code);
    }

    /**
     * 该票种是否涉及资金（价格为 0 的类型走「免费下单」快捷路径）。
     *
     * @return true 表示需要支付
     */
    public boolean isPaidKind() {
        return this != FREE && this != VOUCHER;
    }

    /**
     * 该票种是否支持退款。
     *
     * <p>⚠️ 注意：这只是「类型层面」的粗判断。
     * 精确的可退截止时间由 {@code TicketSpec.refundPolicy()} 决定，
     * 因为同一类型下不同票种可能配置不同的截止小时数。</p>
     *
     * @return true 表示支持退款
     */
    public boolean supportsRefund() {
        return this == REFUNDABLE;
    }
}
