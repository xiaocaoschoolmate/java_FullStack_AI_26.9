package com.smartreserve.common.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 接口限流注解
 *
 * <p><b>【在业务链路中的位置和作用】</b></p>
 * <pre>
 *   C端用户点击「立即预约」
 *     ↓
 *   Nginx（第一层：连接数限制）
 *     ↓
 *   【本注解 @RateLimit】（第二层：应用级限流）← 在 Controller 方法执行【之前】拦截
 *     ↓ 通过
 *   幂等校验 → 风控校验 → 限购校验 → Redis 库存预扣 → 落库
 * </pre>
 * <p>它保护的是<b>后面的所有环节</b>：数据库、Redis、MQ。
 * 若没有它，一次脚本攻击就能让数据库连接池被打满，导致<b>全站不可用</b>。</p>
 *
 * <p><b>【涉及的技术原理】</b></p>
 * <ol>
 *   <li><b>固定窗口限流（本项目实现）</b>：
 *       <pre>
 *   Key = rate:user:{userId}:{yyyyMMddHHmmss}   ← 每秒一个独立计数器
 *   INCR key  →  若返回值 > 阈值 则拒绝  →  首次 INCR 时设置 EXPIRE 1
 *       </pre>
 *       <b>为什么 Key 里带时间戳</b>：每秒一个独立 Key，
 *       天然实现「窗口自动滚动」，无需额外的清理逻辑 ——
 *       上一个窗口的 Key 会在 1 秒后自动过期。
 *       <b>为什么用 Lua 而不是 INCR + EXPIRE 两条命令</b>：
 *       两条命令之间存在时间窗口，若服务在 INCR 成功后、EXPIRE 执行前宕机，
 *       这个 Key 会变成<b>永不过期的僵尸 Key</b> → 该用户被<b>永久限流</b>。
 *       Lua 把两步合并成一次原子执行，彻底消除这个风险。</li>
 *
 *   <li><b>固定窗口的固有缺陷（面试常考）</b>：
 *       <pre>
 *   假设限流 100 QPS，窗口为每秒：
 *   第 0.9 秒：来 100 个请求 → 全部通过（窗口 0 的配额用完）
 *   第 1.1 秒：来 100 个请求 → 全部通过（窗口 1 的配额全新）
 *   → 在 0.9~1.1 秒这 200ms 内实际通过了 200 个请求，是阈值的 2 倍
 *       </pre>
 *       <b>这就是「临界问题」</b>。解决方案：
 *       <br>① <b>滑动窗口</b>（Sentinel 采用）：把 1 秒切成 2~10 个格子，
 *       统计「最近 N 个格子」的总数，平滑掉临界突刺；
 *       <br>② <b>令牌桶</b>（Guava RateLimiter / Sentinel 的 WarmUp）：按固定速率发令牌，
 *       允许一定程度的突发；
 *       <br>③ <b>漏桶</b>：严格匀速，不允许突发（适合下游处理能力固定的场景）。</li>
 *
 *   <li><b>与 Alibaba Sentinel 的对应关系</b>：
 *       <table border="1">
 *         <tr><th>能力</th><th>Sentinel</th><th>本项目</th></tr>
 *         <tr><td>声明式限流</td><td>{@code @SentinelResource(value="x", blockHandler="y")}</td>
 *             <td>{@code @RateLimit(key="x")} —— <b>语义一致</b></td></tr>
 *         <tr><td>限流算法</td><td>滑动窗口 + 令牌桶 + 预热 + 排队等待</td>
 *             <td>固定窗口（简化版）</td></tr>
 *         <tr><td>规则配置</td><td>代码 / 控制台动态下发（无需重启）</td>
 *             <td>注解硬编码（改阈值需重启）</td></tr>
 *         <tr><td>依赖</td><td>需引入 spring-cloud-starter-alibaba-sentinel（20+ jar）</td>
 *             <td><b>零新增依赖</b>（复用已有 Redis）</td></tr>
 *         <tr><td>额外能力</td><td>熔断降级、系统自适应保护、热点参数限流</td>
 *             <td>无</td></tr>
 *       </table>
 *       <b>切换方式</b>：把 {@code RateLimitAspect} 换成 Sentinel 的
 *       {@code SentinelResourceAspect} 即可，业务代码的注解<b>不需要改</b>
 *       （因为本注解的语义是照着 Sentinel 设计的）。</li>
 * </ol>
 *
 * <p><b>【业务边界处理】</b></p>
 * <table border="1">
 *   <tr><th>场景</th><th>处理</th></tr>
 *   <tr><td>Redis 不可用</td>
 *       <td>⚠️ <b>必须放行而不是拒绝</b>（fail-open）。
 *           理由：限流是「保护性措施」，不是「业务正确性要求」。
 *           Redis 挂了就把所有请求都拒绝，等于把「限流故障」升级成「全站不可用」。
 *           <b>但抢票接口的库存预扣必须 fail-close</b>（Redis 挂了直接快速失败），
 *           因为那关系到「不超卖」的正确性。<b>两者策略相反，要分清。</b></td></tr>
 *   <tr><td>取不到 userId（未登录）</td>
 *       <td>降级为 IP 维度限流。⚠️ 绝不能「跳过限流」——
 *           攻击者只要不登录就能绕过所有限制</td></tr>
 *   <tr><td>限流触发</td>
 *       <td>抛 {@code BizException(TOO_MANY_REQUESTS)}，
 *           由全局异常处理器统一返回 {@code {code:429}}，
 *           并带上 {@code Retry-After} 语义的提示文案</td></tr>
 *   <tr><td>阈值配置错误（如设为 0）</td>
 *       <td>切面里做防御性校验：阈值 &lt;= 0 时视为「不限流」并打 WARN 日志，
 *           避免因配置失误导致全部请求被拒</td></tr>
 * </table>
 *
 * <p><b>【并发扩大 10 倍会先出什么问题】</b></p>
 * <ol>
 *   <li><b>第一个瓶颈：Redis 的 QPS</b>。
 *       每次限流判定 = 1 次 Lua 调用（1 次网络往返 + 脚本执行）。
 *       限流本身 QPS 扩大 10 倍 → Redis 调用量扩大 10 倍。
 *       单机 Redis 的 Lua 执行是<b>单线程串行</b>的，
 *       实测约 5~10 万次/秒，而抢票场景下 Redis 还要承担库存预扣、限购校验 ——
 *       <b>三者叠加会先打满 Redis 的 CPU</b>。
 *       <b>应对</b>：① 把限流改成「本地内存令牌桶 + Redis 兜底」双层结构
 *       （本地判断挡住 90% 的请求，只对边界情况查 Redis）；
 *       ② 或用 Sentinel 的本地统计（纯内存，无 Redis 往返）。</li>
 *   <li><b>第二个瓶颈：固定窗口的临界突刺被放大</b>。
 *       QPS 越高，0.9~1.1 秒内涌入双倍请求的概率越大，
 *       数据库承受的瞬时压力是阈值的 2 倍。
 *       <b>应对</b>：改用滑动窗口（Sentinel 的默认实现）。</li>
 *   <li><b>第三个瓶颈：限流 Key 的数量</b>。
 *       每个用户每秒产生一个 Key，10 万用户同时抢票 = 每秒 10 万个 Key。
 *       虽然 TTL 只有 1 秒，但 Redis 的<b>过期键清理是惰性 + 定期抽样</b>的，
 *       瞬时内存占用会明显上升。
 *       <b>应对</b>：把窗口从 1 秒放宽到 5~10 秒（减少 Key 数量），
 *       或改用「令牌桶」（每用户一个 Key，而非每秒一个）。</li>
 * </ol>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface RateLimit {

    /**
     * 限流 Key 的业务前缀（必填）。
     * <p>如 {@code reservation:submit}、{@code auth:send-code}。</p>
     *
     * @return 业务前缀
     */
    String key();

    /**
     * 窗口内允许的最大请求数。
     *
     * @return 阈值
     */
    int limit() default 5;

    /**
     * 窗口大小（秒）。
     * <p>⚠️ 建议不要小于 1 秒：窗口越小，Key 数量越多，Redis 压力越大。</p>
     *
     * @return 窗口秒数
     */
    int window() default 1;

    /**
     * 限流维度。
     *
     * @return 维度
     */
    Dimension dimension() default Dimension.USER;

    /**
     * 触发限流时的提示文案。
     *
     * @return 提示
     */
    String message() default "当前操作人数过多，请稍后重试";

    /**
     * 限流维度枚举。
     */
    enum Dimension {
        /**
         * 按用户 ID 限流（推荐）。
         * <p>最公平，一个用户刷不影响其他用户。</p>
         */
        USER,

        /**
         * 按客户端 IP 限流。
         * <p>用于「未登录」场景，或作为用户维度之外的补充防线
         * （防「一个 IP 注册大量账号绕过用户级限流」）。</p>
         */
        IP,

        /**
         * 全局限流（不区分用户）。
         * <p>最后一道闸门：即使前面都被绕过，也能保护后端。
         * ⚠️ 全局阈值必须远大于单用户阈值，否则会误伤正常用户。</p>
         */
        GLOBAL
    }
}
