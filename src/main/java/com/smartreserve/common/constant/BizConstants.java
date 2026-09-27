package com.smartreserve.common.constant;

/**
 * 业务通用常量
 *
 * <p><b>职责</b>：集中存放跨模块复用的「非配置化」常量，消灭魔法值。</p>
 *
 * <p><b>为什么这些常量不放进 application.yml（设计决策解释）</b>：</p>
 * <ul>
 *   <li><b>不会因环境而变</b>：如「逻辑删除标记 0/1」在任何环境都一样，
 *       放配置里只会增加「改了配置导致数据错乱」的风险。</li>
 *   <li><b>需要编译期引用</b>：如 MDC 的 key 名被 Filter 与 Result 同时使用，
 *       必须是编译期常量（{@code static final String}）才能被编译器内联优化。</li>
 *   <li><b>判断标准</b>：会随环境/运营调整而变的（如支付超时时长）→ 配置；
 *       纯粹的技术约定（如 traceId 的 key）→ 常量。</li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li>常量类应声明为 {@code final} 且构造器私有，防止被继承和实例化。</li>
 *   <li>{@code interface} 也可以定义常量（隐式 public static final），
 *       但《阿里巴巴Java开发手册》明确禁止用接口存放常量（会造成"常量接口"反模式），
 *       必须用 final class。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
public final class BizConstants {

    /**
     * 私有构造器，禁止实例化
     */
    private BizConstants() {
        throw new UnsupportedOperationException("常量类禁止实例化");
    }

    // ==================== MDC 链路追踪 ====================

    /**
     * MDC 中存放链路追踪 ID 的 key。
     * <p>被 {@code TraceIdFilter}（写入）与 {@code Result}（读取）共用，
     * 所以必须是编译期常量，避免两边写错字符串导致 traceId 恒为 null。</p>
     */
    public static final String MDC_TRACE_ID = "traceId";

    /**
     * HTTP 请求头中携带链路追踪 ID 的字段名。
     * <p>网关/上游服务可通过该头传递已有 traceId，实现全链路串联。</p>
     */
    public static final String HEADER_TRACE_ID = "X-Trace-Id";

    /**
     * HTTP 请求头中携带客户端真实 IP 的字段名（经 Nginx 转发后由该头传递）。
     */
    public static final String HEADER_REAL_IP = "X-Real-IP";

    /**
     * 经代理转发时的原始 IP 列表头。
     */
    public static final String HEADER_FORWARDED_FOR = "X-Forwarded-For";

    // ==================== 逻辑删除 ====================

    /**
     * 未删除
     */
    public static final int NOT_DELETED = 0;

    /**
     * 已删除
     */
    public static final int DELETED = 1;

    // ==================== 分页 ====================

    /**
     * 默认页码
     */
    public static final long DEFAULT_PAGE_CURRENT = 1L;

    /**
     * 默认每页条数
     */
    public static final long DEFAULT_PAGE_SIZE = 20L;

    /**
     * 每页条数上限。
     * <p>⚠️ 必须限制！否则恶意请求 {@code ?size=1000000} 会拖垮数据库并撑爆内存。</p>
     */
    public static final long MAX_PAGE_SIZE = 100L;

    // ==================== 通用状态 ====================

    /**
     * 通用启用状态
     */
    public static final int STATUS_ENABLED = 1;

    /**
     * 通用禁用状态
     */
    public static final int STATUS_DISABLED = 0;

    /**
     * 通用「是」
     */
    public static final int YES = 1;

    /**
     * 通用「否」
     */
    public static final int NO = 0;

    // ==================== 业务默认值（可被配置覆盖，此处为兜底） ====================

    /**
     * 默认支付超时时间（分钟）。对应状态机 10 PENDING_PAY → 60 TIMEOUT_CLOSED。
     */
    public static final int DEFAULT_PAY_TIMEOUT_MINUTES = 15;

    /**
     * 默认每人每场次限购数。
     */
    public static final int DEFAULT_PER_USER_LIMIT = 2;

    /**
     * 候补递补后的支付时限（分钟）。
     */
    public static final int DEFAULT_WAITLIST_PAY_TIMEOUT_MINUTES = 5;

    /**
     * 单次预约的最大数量上限（业务硬约束，防止前端传 quantity=9999）。
     */
    public static final int MAX_QUANTITY_PER_ORDER = 2;

    // ==================== 异步线程 ====================

    /**
     * 通用异步线程池名称前缀。用于日志中区分不同线程池的任务。
     */
    public static final String ASYNC_THREAD_PREFIX = "sr-async-";

    /**
     * 定时任务线程池名称前缀。
     */
    public static final String SCHEDULE_THREAD_PREFIX = "sr-schedule-";
}
