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
 * <p><b>职责</b>：定义预约单的全部状态、状态码，以及「哪些流转是合法的」，
 * 是整个预约域唯一的权威定义。</p>
 *
 * <p><b>一、为什么数据库存 tinyint 数字码，而不是枚举字符串</b></p>
 * <table border="1">
 *   <tr><th>#</th><th>理由</th><th>说明</th></tr>
 *   <tr><td>1</td><td>存储与索引体积</td>
 *       <td>tinyint 占 1 字节；varchar(20) 存 "PENDING_PAY" 占 12 字节。
 *           预约单是亿级目标表，1 亿行可省约 1GB；更关键的是索引页能装更多条目，
 *           B+ 树高度更低、查询更快。</td></tr>
 *   <tr><td>2</td><td>比较与排序开销</td>
 *       <td>数字比较是 CPU 单指令；字符串比较需逐字符 + 字符集排序规则（collation）计算。</td></tr>
 *   <tr><td>3</td><td><b>状态区间查询（最重要）</b></td>
 *       <td>数字码可设计成语义区间：0-9 处理中 / 10-19 待支付 / 20-29 已支付 /
 *           40-49 终态成功 / 50-69 终态关闭 / 90+ 异常。
 *           于是能写 {@code WHERE status BETWEEN 10 AND 19} 一次捞出所有「待支付类」状态，
 *           字符串枚举做不到这种「按类别查询」。</td></tr>
 *   <tr><td>4</td><td>文案演进零成本</td>
 *       <td>需求改文案（"待支付"→"待付款"）时，字符串枚举需<b>全表数据迁移</b>；
 *           数字码只需改本枚举的 desc 字段，数据库一行不动。</td></tr>
 *   <tr><td>5</td><td>多端传输体积</td>
 *       <td>状态码会出现在 MQ 消息体、Redis value、HTTP 响应中。
 *           数字码的 JSON 序列化体积远小于字符串，高 QPS 下带宽节省可观。</td></tr>
 *   <tr><td>6</td><td>不牺牲可读性</td>
 *       <td>代码里<b>永不出现魔法数字</b>：统一通过 {@code OrderStatus.PENDING_PAY.getCode()} 取值。
 *           可读性由 Java 侧承担，性能由 DB 侧承担。</td></tr>
 *   <tr><td>7</td><td>可位运算扩展</td>
 *       <td>主状态用数字码，附加状态（支付/核销/退款）可用 bit 打包进一个 int，
 *           一次读取拿到全部状态位。字符串枚举无法做位运算。</td></tr>
 *   <tr><td>8</td><td>跨语言一致</td>
 *       <td>数字码在 Java / 前端 JS / SQL / MQ 消费端语义完全一致，
 *           不存在大小写、驼峰、下划线命名差异导致的匹配 bug。</td></tr>
 * </table>
 *
 * <p><b>二、状态区间划分</b></p>
 * <pre>
 *   0  ┃ 处理中（对用户不可见的中间态）
 *  10~19 ┃ 待支付
 *  20~29 ┃ 支付进行中
 *  30~39 ┃ 已支付
 *  40~49 ┃ 终态：成功（已核销）
 *  50~69 ┃ 终态：关闭（取消 / 超时）
 *  70~89 ┃ 退款流程
 *  90+  ┃ 异常，需人工介入
 * </pre>
 *
 * <p><b>三、状态机设计原则：白名单 + CAS 双保险</b></p>
 * <ul>
 *   <li><b>白名单</b>（{@link #ALLOWED_TRANSITIONS}）：拦住「逻辑上不该发生」的流转
 *       （代码 bug、误调用）。例如「已核销 → 退款中」在业务上就不允许。</li>
 *   <li><b>CAS</b>（{@code UPDATE ... WHERE id=? AND status=?}）：拦住「并发下同时发生」的流转
 *       （重复回调、定时任务与用户操作撞车）。</li>
 *   <li>前者防错，后者防乱，缺一不可。</li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>静态 Map 缓存代替 values() 线性查找</b>：{@link #of(int)} 在状态机校验里被高频调用，
 *       {@code values()} 是 O(n) 数组遍历，用 Map 是 O(1)。
 *       ⚠️ 注意枚举的静态字段初始化顺序：{@code CACHE} 必须在枚举常量<b>之后</b>声明，
 *       否则会因常量尚未初始化而拿到 null。</li>
 *   <li><b>EnumSet</b>：JDK 专为枚举设计的位向量集合，比 HashSet 更省内存、更快。</li>
 *   <li>{@code Map.of} 返回不可变 Map，防止外部误改状态机定义。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Getter
@RequiredArgsConstructor
public enum OrderStatus {

    /**
     * 0 已受理 —— Redis 预扣成功，等待异步出票。
     * <p>⚠️ 这是对用户<b>不可见</b>的中间态，通常只存在几十毫秒。
     * 用户看到「已受理」会困惑，所以查询接口需要把它映射为「处理中」。</p>
     */
    CREATED(0, "已受理"),

    /**
     * 10 待支付 —— 出票完成，等待用户支付（15 分钟倒计时）。
     */
    PENDING_PAY(10, "待支付"),

    /**
     * 20 支付中 —— 已发起支付，等待渠道回调。
     * <p>为什么要单独一个状态：支付回调是异步的，这段时间内订单既不是「待支付」
     * 也不是「已支付」。若不区分，用户重复点击支付会创建多条支付流水。</p>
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
     * 70 退款中 —— 已发起退款，等待渠道结果。
     * <p>⚠️ 资金操作以渠道最终状态为准，本状态<b>不可盲目重试</b>。</p>
     */
    REFUNDING(70, "退款中"),

    /**
     * 80 已退款 —— 终态。
     */
    REFUNDED(80, "已退款"),

    /**
     * 90 异常处理中 —— 需人工介入（库存不一致、MQ 死信等）。
     * <p>系统不可能覆盖所有情况，「人工兜底通道」是生产系统必备能力。</p>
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

    // ==================================================================================
    //  状态机白名单 —— 唯一定义「合法流转」的地方
    // ==================================================================================

    /**
     * 合法流转白名单。
     *
     * <p>⚠️ 只列出「允许的」流转，未列出的<b>一律拒绝</b>。
     * 这与「黑名单」思路相反，但更安全：新增状态时若忘记补充，会直接拒绝而非静默放行。</p>
     */
    private static final Map<OrderStatus, Set<OrderStatus>> ALLOWED_TRANSITIONS = Map.of(
            // 0 已受理：出票成功 → 待支付；出票失败 → 异常
            CREATED, EnumSet.of(PENDING_PAY, EXCEPTION),

            // 10 待支付：发起支付 → 支付中；用户取消 → 已取消；超时 → 超时关闭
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
     * 状态码 → 枚举 的 O(1) 查找缓存。
     * <p>⚠️ 必须声明在枚举常量之后，否则静态初始化顺序会导致缓存为 null。</p>
     */
    private static final Map<Integer, OrderStatus> CODE_CACHE =
            Arrays.stream(values()).collect(Collectors.toUnmodifiableMap(OrderStatus::getCode, Function.identity()));

    /**
     * 终态集合。终态不可再流转，用于快速判断。
     */
    private static final Set<OrderStatus> FINAL_STATUSES =
            Collections.unmodifiableSet(EnumSet.of(USED, CANCELLED, TIMEOUT_CLOSED, REFUNDED));

    /**
     * 未支付类状态集合。
     * <p>用于「超时扫描」与「我的预约 - 待支付 Tab」查询，
     * 对应 SQL：{@code WHERE status BETWEEN 10 AND 19}。</p>
     */
    private static final Set<OrderStatus> UNPAID_STATUSES =
            Collections.unmodifiableSet(EnumSet.of(PENDING_PAY, PAYING));

    // ==================================================================================
    //  查询与校验方法
    // ==================================================================================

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
     * 根据状态码获取枚举，非法时返回 null（不抛异常）。
     * <p>使用场景：处理历史脏数据或第三方数据时，不希望因单个非法值中断整个流程。</p>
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
     * 校验流转是否合法，非法则抛异常。
     *
     * <p>用法：在状态变更前调用，作为「白名单」防线。</p>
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
     * 获取当前状态允许流转到的所有目标状态。
     *
     * @return 不可变的目标状态集合
     */
    public Set<OrderStatus> allowedTargets() {
        return Collections.unmodifiableSet(
                ALLOWED_TRANSITIONS.getOrDefault(this, Collections.emptySet()));
    }

    /**
     * 获取「未支付类」状态码的最小值，用于生成 SQL 区间条件。
     *
     * <p>这是「数字码区间设计」的实际收益：{@code WHERE status BETWEEN 10 AND 19}
     * 能一次命中所有待支付类状态，且能走索引。</p>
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
