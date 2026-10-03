package com.smartreserve.aspect;

import com.smartreserve.common.annotation.RateLimit;
import com.smartreserve.common.constant.BizConstants;
import com.smartreserve.common.constant.LuaScriptConstants;
import com.smartreserve.common.constant.RedisKeyConstants;
import com.smartreserve.common.context.UserContext;
import com.smartreserve.common.exception.BizException;
import com.smartreserve.common.result.ResultCode;
import com.smartreserve.common.util.IpUtil;
import com.smartreserve.common.util.RedisUtil;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.annotation.Pointcut;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * 限流切面
 *
 * <p><b>【在业务链路中的位置和作用】</b></p>
 * <pre>
 *   HTTP 请求
 *     ↓
 *   TraceIdFilter（链路追踪）
 *     ↓
 *   AuthInterceptor（鉴权，写入 UserContext）
 *     ↓
 *   【本切面 @Order(20)】限流判定 ← 在 Controller 方法执行【之前】拦截
 *     ↓ 通过
 *   OpLogAspect @Order(30)（审计）
 *     ↓
 *   Controller → Service → Redis 预扣 → 落库
 * </pre>
 * <p><b>⚠️ 为什么 order 必须大于 AuthInterceptor</b>：
 * 限流维度优先用「用户 ID」，而 userId 是鉴权拦截器写入 {@code UserContext} 的。
 * 若限流排在鉴权之前，取不到 userId，只能退化成 IP 限流 ——
 * 而 IP 限流对「同一公司/学校出口 IP」的正常用户非常不友好。</p>
 *
 * <p><b>【涉及的技术原理】</b></p>
 * <ol>
 *   <li><b>固定窗口计数器的原子性</b>：
 *       <pre>
 *   ❌ 两条命令（存在竞态窗口）：
 *      Long n = INCR rate:user:10001:20260916193000
 *      if (n == 1) EXPIRE key 1     ← 若此处进程崩溃，Key 永不过期 → 用户被永久限流
 *
 *   ✅ Lua 脚本（原子）：
 *      local current = redis.call('INCR', KEYS[1])
 *      if current == 1 and ttl > 0 then
 *          redis.call('EXPIRE', KEYS[1], ttl)
 *      end
 *      return current > maxCount and 0 or 1
 *       </pre>
 *       Redis 单线程执行 Lua，中间不会插入其他命令，因此「INCR + 条件 EXPIRE」是原子的。</li>
 *
 *   <li><b>为什么 Key 里带时间戳（而不是固定 Key + TTL）</b>：
 *       <pre>
 *   固定 Key + TTL 1 秒的做法：
 *      t=0.0s  INCR → 1，EXPIRE 1
 *      t=0.9s  INCR → 100（用满配额）
 *      t=1.0s  Key 过期，计数归零
 *      t=1.0s  INCR → 1（新窗口开始）
 *      → 问题：如果 t=0.0s 的请求稍慢，Key 的过期时刻会与「整秒边界」错开，
 *        不同用户的窗口起点不一致，限流不够均匀
 *
 *   带时间戳的做法：
 *      Key = rate:user:10001:20260916193000（精确到秒）
 *      → 所有用户在同一整秒内共享同一个窗口起点，天然对齐
 *      → 上一个窗口的 Key 会在 1 秒后自动过期，无需清理任务
 *       </pre></li>
 *
 *   <li><b>fail-open 还是 fail-close（关键设计决策）</b>：
 *       <table border="1">
 *         <tr><th>场景</th><th>策略</th><th>理由</th></tr>
 *         <tr><td><b>限流</b>（本切面）</td><td><b>fail-open</b>（Redis 挂了就放行）</td>
 *             <td>限流是「保护性措施」不是「正确性要求」。
 *                 若 Redis 挂了就拒绝所有请求，等于把「限流组件故障」
 *                 升级成「全站不可用」—— 反而放大了故障影响</td></tr>
 *         <tr><td><b>库存预扣</b></td><td><b>fail-close</b>（Redis 挂了就快速失败）</td>
 *             <td>库存预扣关系到「不超卖」的<b>正确性</b>。
 *                 若降级为「直接查 DB 扣减」，流量洪峰会打垮数据库</td></tr>
 *       </table>
 *       <b>同一个系统里两种相反的策略，取决于「这个操作是保护性还是正确性」。</b></li>
 * </ol>
 *
 * <p><b>【业务边界处理】</b></p>
 * <table border="1">
 *   <tr><th>边界场景</th><th>处理方式</th></tr>
 *   <tr><td>Redis 不可用</td>
 *       <td>捕获异常 → 打 WARN → <b>放行</b>（fail-open）</td></tr>
 *   <tr><td>未登录（取不到 userId）</td>
 *       <td>降级为 IP 维度。⚠️ 绝不「跳过限流」—— 否则不登录就能绕过所有限制</td></tr>
 *   <tr><td>连 IP 也取不到</td>
 *       <td>降级为 GLOBAL 维度。最后一道闸门，宁可全局误伤也不能完全放开</td></tr>
 *   <tr><td>阈值配置为 0 或负数</td>
 *       <td>视为「不限流」并打 WARN。<b>防御性设计</b>：
 *           配置失误不应该导致全部请求被拒</td></tr>
 *   <tr><td>窗口设为 0</td>
 *       <td>兜底为 1 秒。窗口 0 会导致 Key 立即过期，限流完全失效</td></tr>
 * </table>
 *
 * <p><b>【并发扩大 10 倍会先出什么问题】</b></p>
 * <ol>
 *   <li><b>最先出问题的是 Redis 的 Lua 执行队列</b>。
 *       每次限流判定 = 1 次 {@code EVALSHA} 往返。
 *       Redis 执行 Lua 时<b>阻塞整个实例</b>（单线程模型），
 *       限流 QPS 扩大 10 倍后，Redis 上会排起长队 ——
 *       而抢票链路里 Redis 还要做库存预扣、限购校验、幂等判定，
 *       <b>限流的排队会拖慢所有 Redis 操作</b>，形成连锁反应。
 *       <b>应对</b>：改为「本地内存令牌桶（Guava RateLimiter）+ Redis 兜底」
 *       双层结构，本地挡住 90% 的判定请求。</li>
 *   <li><b>其次是固定窗口的临界突刺</b>。
 *       窗口边界处（如第 0.95~1.05 秒）涌入的请求量可能是阈值的 2 倍，
 *       这些请求会全部打到数据库。
 *       <b>应对</b>：改滑动窗口（把 1 秒切成 5 个 200ms 的格子，统计最近 5 格），
 *       或改用令牌桶平滑突发。</li>
 *   <li><b>再次是限流 Key 的内存占用</b>。
 *       10 万并发用户 × 每秒 1 个 Key = 每秒产生 10 万个 Key。
 *       Redis 的过期清理是「惰性删除 + 定期抽样」，瞬时内存会明显上涨。
 *       <b>应对</b>：① 窗口从 1 秒放宽到 5 秒（Key 数量降为 1/5）；
 *       ② 改用「每用户一个固定 Key + 令牌桶」，Key 总数 = 用户数（不再随时间增长）。</li>
 *   <li><b>最后才是切面本身的性能开销</b>。
 *       AOP 反射 + 注解读取的开销远小于一次 Redis 往返，
 *       在 QPS 扩大 10 倍时它不会是瓶颈。但应缓存注解元信息避免重复反射。</li>
 * </ol>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Aspect
@Component
@RequiredArgsConstructor
@Order(20)
public class RateLimitAspect {

    private final RedisUtil redisUtil;

    /**
     * 限流 Key 的时间戳格式（精确到秒）
     */
    private static final DateTimeFormatter WINDOW_FORMAT = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");

    /**
     * 切点：所有标注了 {@code @RateLimit} 的方法。
     */
    @Pointcut("@annotation(com.smartreserve.common.annotation.RateLimit)")
    public void rateLimitPointcut() {
        // 切点方法体为空 —— @Pointcut 只用于定义切点表达式
    }

    /**
     * 环绕通知：限流判定。
     *
     * @param joinPoint 连接点
     * @return 原方法返回值
     * @throws Throwable 原方法抛出的异常
     */
    @Around("rateLimitPointcut() && @annotation(rateLimit)")
    public Object around(ProceedingJoinPoint joinPoint, RateLimit rateLimit) throws Throwable {
        // ---------- ① 防御性校验：阈值非法时视为不限流 ----------
        int limit = rateLimit.limit();
        if (limit <= 0) {
            log.warn("[限流] 阈值配置非法（{}），本次不限流: key={}", limit, rateLimit.key());
            return joinPoint.proceed();
        }
        // 窗口最小 1 秒：窗口为 0 会导致 Key 立即过期，限流完全失效
        int window = Math.max(rateLimit.window(), 1);

        // ---------- ② 构建限流 Key ----------
        String rateKey = buildRateKey(rateLimit, window);

        // ---------- ③ 执行 Lua 原子限流判定 ----------
        Long allowed;
        try {
            allowed = redisUtil.executeLua(
                    LuaScriptConstants.RATE_LIMIT_SCRIPT,
                    List.of(rateKey),
                    limit,
                    window);
        } catch (Exception e) {
            // ⚠️ fail-open：限流是「保护性措施」不是「正确性要求」。
            //    Redis 挂了就拒绝所有请求，等于把「限流组件故障」升级成「全站不可用」
            log.warn("[限流] Redis 异常，降级放行（fail-open）: key={}", rateLimit.key(), e);
            return joinPoint.proceed();
        }

        // ---------- ④ 判定结果 ----------
        if (allowed == null || allowed == 0L) {
            // 记录被限流的用户，便于风控分析与封禁决策
            log.warn("[限流触发] key={}, dimension={}, limit={}/{}, userId={}, ip={}",
                    rateLimit.key(), rateLimit.dimension(), limit, window + "s",
                    UserContext.getUserId(), currentIp());
            throw new BizException(ResultCode.RATE_LIMIT_EXCEEDED, rateLimit.message());
        }

        return joinPoint.proceed();
    }

    // ==================================================================================
    //  私有辅助方法
    // ==================================================================================

    /**
     * 构建限流 Key。
     *
     * <p>Key 形态由 {@link RedisKeyConstants} 集中管理，分两种：</p>
     * <ul>
     *   <li>单秒窗口（{@code window == 1}）：{@code rate:{维度}:{标识}:{yyyyMMddHHmmss}}</li>
     *   <li>多秒窗口（{@code window > 1}）：{@code rate:{维度}:{标识}:{业务key}:{桶号}}</li>
     * </ul>
     *
     * <p>⚠️ <b>降级链路</b>：USER → IP → GLOBAL。
     * 每一层都取不到时才降级到下一层，<b>绝不会「跳过限流」</b>。</p>
     *
     * @param rateLimit 注解
     * @param window    窗口秒数
     * @return 限流 Key
     */
    private String buildRateKey(RateLimit rateLimit, int window) {
        String identity = resolveIdentity(rateLimit.dimension());
        // 维度名（user / ip / global）—— 三个维度共用 RATE_LIMIT 模板，Key 形态由常量类集中管理
        String dimension = rateLimit.dimension().name().toLowerCase();

        if (window == 1) {
            // 单秒窗口：Key 带秒级时间戳，每秒自动滚动
            return String.format(RedisKeyConstants.RATE_LIMIT,
                    dimension,
                    identity,
                    LocalDateTime.now().format(WINDOW_FORMAT));
        }

        // 多秒窗口：用「当前时间 / 窗口大小」做分桶，保证同一窗口内的请求落在同一个 Key 上
        long bucket = System.currentTimeMillis() / 1000 / window;
        return String.format(RedisKeyConstants.RATE_LIMIT_BUCKET,
                dimension,
                identity,
                rateLimit.key(),
                bucket);
    }

    /**
     * 解析限流主体标识（带降级）。
     *
     * <p><b>⚠️ 降级顺序不能反</b>：
     * 先按注解指定的维度取，取不到再退到 IP，最后退到 GLOBAL。
     * 若直接「取不到就跳过限流」，攻击者只要不登录就能绕过所有限制。</p>
     *
     * @param dimension 注解指定的维度
     * @return 主体标识
     */
    private String resolveIdentity(RateLimit.Dimension dimension) {
        switch (dimension) {
            case USER -> {
                Long userId = UserContext.getUserId();
                if (userId != null) {
                    return String.valueOf(userId);
                }
                // 降级：未登录时按 IP 限流
                String ip = currentIp();
                if (ip != null) {
                    return "ip:" + ip;
                }
                return "anonymous";
            }
            case IP -> {
                String ip = currentIp();
                return ip == null ? "unknown" : ip;
            }
            case GLOBAL -> {
                // 全局限流：不区分主体，所有请求共享同一个计数器
                return "all";
            }
            default -> {
                return "unknown";
            }
        }
    }

    /**
     * 获取当前请求的客户端 IP。
     *
     * @return IP，无请求上下文时返回 null
     */
    private String currentIp() {
        try {
            ServletRequestAttributes attributes =
                    (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
            if (attributes == null) {
                return null;
            }
            HttpServletRequest request = attributes.getRequest();
            return IpUtil.getClientIp(request);
        } catch (Exception e) {
            return null;
        }
    }
}
