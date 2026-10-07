package com.smartreserve.common.constant;

import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.List;

/**
 * Lua 脚本常量（Redis 原子操作的核心）
 *
 * <p><b>职责</b>：集中存放本项目所有 Lua 脚本，避免脚本散落在 Service 里难以维护。</p>
 *
 * <p><b>为什么这些操作「必须」用 Lua（而不是多条 Redis 命令）</b></p>
 * <table border="1">
 *   <tr><th>方案</th><th>能否保证原子</th><th>说明</th></tr>
 *   <tr><td>多条 Redis 命令</td><td>❌</td>
 *       <td>GET 库存 → 判断 → DECRBY 之间存在时间窗口，并发下必然超卖</td></tr>
 *   <tr><td>MULTI / EXEC 事务</td><td>❌</td>
 *       <td>Redis 事务<b>不支持在事务内读取值再据此分支</b>，
 *           EXEC 前所有命令都已入队，无法根据 WATCH 之外的值做条件判断</td></tr>
 *   <tr><td>分布式锁</td><td>⚠️ 可以但代价大</td>
 *       <td>锁粒度大、需处理锁超时与续期、锁失效后仍需校验库存。
 *           在 QPS 3000 的抢票场景下，锁竞争会成为瓶颈</td></tr>
 *   <tr><td><b>Lua 脚本</b></td><td>✅</td>
 *       <td>Redis 单线程执行脚本，执行期间不会插入其他命令，天然原子。
 *           且「检查 + 修改」可以在脚本内一次完成</td></tr>
 * </table>
 *
 * <p><b>Lua 脚本编写铁律（违反会引发生产事故）</b></p>
 * <ol>
 *   <li><b>所有 Key 必须通过 {@code KEYS[]} 传入</b>，禁止硬编码。
 *       Redis Cluster 会根据 KEYS 计算分片槽位；硬编码的 Key 会路由到错误节点直接报错。</li>
 *   <li><b>脚本必须短小、无循环、无全库扫描</b>。
 *       Redis 执行 Lua 时会<b>阻塞整个实例</b>（单线程模型），
 *       一个耗时 100ms 的脚本会让该实例上所有请求延迟 100ms。</li>
 *   <li><b>返回值类型必须固定</b>（本项目统一返回 Integer 或 Long），
 *       避免 Java 侧做复杂的类型判断。</li>
 *   <li><b>所有 Key 必须设置 TTL 或有明确的清理策略</b>，
 *       防止脚本创建的 Key 变成僵尸数据。</li>
 * </ol>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li>{@code DefaultRedisScript} 是 {@code RedisScript} 的默认实现。
 *       用 {@code static final} 声明可复用同一个实例，
 *       它内部缓存了脚本的 SHA1，后续用 {@code EVALSHA} 执行，省去重复传输脚本正文的开销。</li>
 *   <li>脚本用 {@code local} 声明变量，避免污染 Lua 全局环境（Redis 的 Lua 环境在多个脚本间共享）。</li>
 *   <li>{@code tonumber()} 必须显式调用：Redis 传给 Lua 的参数都是<b>字符串</b>类型，
 *       直接用 {@code >=} 比较字符串会得到字典序结果（"10" &lt; "9"）。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
public final class LuaScriptConstants {

    private LuaScriptConstants() {
        throw new UnsupportedOperationException("常量类禁止实例化");
    }

    // ==================================================================================
    //  脚本一：库存原子预扣（抢票链路最核心的脚本）
    // ==================================================================================

    /**
     * 库存预扣脚本。
     *
     * <p><b>KEYS[1]</b>：票种库存 Key，形如 {@code stock:{sessionId}:{ticketTypeId}}</p>
     * <p><b>ARGV[1]</b>：需要预扣的数量（如 1 或 2）</p>
     * <p><b>ARGV[2]</b>：库存 Key 的 TTL（秒），用于兜底设置过期时间</p>
     *
     * <p><b>返回值语义（固定为整数，避免 Java 侧类型判断）</b></p>
     * <table border="1">
     *   <tr><th>返回值</th><th>含义</th><th>Java 侧处理</th></tr>
     *   <tr><td>1</td><td>预扣成功</td><td>继续落库、发 MQ 出票消息</td></tr>
     *   <tr><td>0</td><td>库存不足</td><td>返回「已售罄」或转入候补队列</td></tr>
     *   <tr><td>-1</td><td>库存 Key 不存在（未预热或已过期）</td>
     *       <td>⚠️ <b>快速失败</b>，绝不能降级为查 DB 扣减</td></tr>
     *   <tr><td>-2</td><td>请求数量非法（&lt;= 0）</td><td>参数校验异常，直接拒绝</td></tr>
     * </table>
     *
     * <p><b>⚠️ 脚本内的三个关键设计</b></p>
     * <ol>
     *   <li><b>先判断再扣减</b>：{@code if currentStock >= quantity} 保证不会扣成负数。
     *       这是防超卖的根本 —— DECRBY 本身不检查下界。</li>
     *   <li><b>不存在则返回 -1 而不自动初始化</b>：
     *       如果脚本在 Key 不存在时自动用 DB 的库存初始化，
     *       那么在「库存已被抢空且 Key 恰好过期」的瞬间，
     *       会凭空恢复出库存，造成<b>超卖</b>。宁可失败也不能猜。</li>
     *   <li><b>TTL 兜底</b>：只在 Key 没有 TTL 时设置（{@code ttl < 0}），
     *       避免每次抢票都重置过期时间导致 Key 永不过期。</li>
     * </ol>
     */
    public static final RedisScript<Long> STOCK_DEDUCT_SCRIPT = new DefaultRedisScript<>("""
            local stockKey = KEYS[1]
            local quantity = tonumber(ARGV[1])
            local ttlSeconds = tonumber(ARGV[2])

            -- 参数合法性校验：数量必须为正整数
            if quantity == nil or quantity <= 0 then
                return -2
            end

            -- 检查库存 Key 是否存在
            local currentStock = redis.call('GET', stockKey)
            if currentStock == false then
                return -1
            end

            currentStock = tonumber(currentStock)

            -- 核心：先判断再扣减，保证库存不会被扣成负数
            if currentStock < quantity then
                return 0
            end

            redis.call('DECRBY', stockKey, quantity)

            -- TTL 兜底：仅在 Key 无过期时间时设置，避免每次请求都重置 TTL
            if ttlSeconds > 0 then
                local ttl = redis.call('TTL', stockKey)
                if ttl < 0 then
                    redis.call('EXPIRE', stockKey, ttlSeconds)
                end
            end

            return 1
            """, Long.class);

    // ==================================================================================
    //  脚本二：库存回补（取消 / 超时 / 退款时释放库存）
    // ==================================================================================

    /**
     * 库存回补脚本。
     *
     * <p><b>KEYS[1]</b>：票种库存 Key</p>
     * <p><b>ARGV[1]</b>：回补数量</p>
     * <p><b>ARGV[2]</b>：库存上限（total_stock），防止重复回补导致库存虚增</p>
     * <p><b>ARGV[3]</b>：<b>兜底</b> TTL（秒）—— 仅在 Key 原本没有 TTL 时使用。
     * 正常情况下脚本会<b>还原 Key 原有的 TTL</b>（因为 {@code SET} 会清除它），
     * 所以传入值不会覆盖由场次停售时间算出的真实寿命。</p>
     *
     * <p><b>返回值</b>：1 成功 / 0 Key 不存在（需从 DB 重建）/ -1 已达上限（重复回补，拒绝）</p>
     *
     * <p><b>⚠️ 为什么必须做「上限保护」</b>：
     * 库存回补可能被多处触发（用户取消、超时关闭、退款成功、人工修正）。
     * 若某个环节重复触发，库存会被反复加回去，最终出现
     * 「剩余票数 100，但实际只卖出了 10 张」的幽灵库存 —— 这同样是超卖的反面灾难。
     * 用 {@code min(currentStock + quantity, totalStock)} 的语义把它挡住。</p>
     */
    public static final RedisScript<Long> STOCK_ROLLBACK_SCRIPT = new DefaultRedisScript<>("""
            local stockKey = KEYS[1]
            local quantity = tonumber(ARGV[1])
            local maxStock = tonumber(ARGV[2])
            local ttlSeconds = tonumber(ARGV[3])

            if quantity == nil or quantity <= 0 then
                return -1
            end

            local currentStock = redis.call('GET', stockKey)
            if currentStock == false then
                -- Key 不存在：不能凭猜测加库存，交给上层从 DB 重建
                return 0
            end

            currentStock = tonumber(currentStock)

            -- 上限保护：已经达到总库存说明此前已回补过，拒绝重复回补
            if currentStock >= maxStock then
                return -1
            end

            local targetStock = currentStock + quantity
            if targetStock > maxStock then
                targetStock = maxStock
            end

            -- ⚠️ SET 会清除 Key 原有的 TTL，所以先把剩余 TTL 读出来，写完再还原。
            --    不能直接用传入的 ttlSeconds 覆盖 —— 那只是「兜底值」，
            --    而 Key 的真实寿命应由场次停售时间决定（实测长窗口场次可达 441 小时）。
            --    历史上这里无条件 EXPIRE(ttlSeconds)，把长窗口场次的库存键寿命
            --    从数百小时砍到 7 天，导致窗口后半段库存键提前消失。
            local remainingTtl = redis.call('TTL', stockKey)

            redis.call('SET', stockKey, targetStock)

            if remainingTtl > 0 then
                -- 原本有 TTL → 原样还原，不做任何改动
                redis.call('EXPIRE', stockKey, remainingTtl)
            elseif ttlSeconds > 0 then
                -- 原本就没有 TTL（异常数据）→ 用兜底值补一个，避免 Key 永不过期
                redis.call('EXPIRE', stockKey, ttlSeconds)
            end

            return 1
            """, Long.class);

    // ==================================================================================
    //  脚本三：限购校验 + 占用（一次完成，避免两次往返）
    // ==================================================================================

    /**
     * 限购校验并占用额度脚本。
     *
     * <p><b>KEYS[1]</b>：用户限购 Hash Key，形如 {@code quota:{sessionId}:{userId}}</p>
     * <p><b>ARGV[1]</b>：Hash field（票种ID）</p>
     * <p><b>ARGV[2]</b>：本次预约数量</p>
     * <p><b>ARGV[3]</b>：限购上限</p>
     * <p><b>ARGV[4]</b>：Key 的 TTL（秒）</p>
     *
     * <p><b>返回值</b>：1 成功 / 0 超出限购 / -1 参数非法</p>
     *
     * <p><b>为什么把「校验」和「占用」放在同一个脚本</b>：
     * 如果分成「先 HGET 校验，再 HINCRBY 占用」两步，
     * 用户快速连点两次时两个请求可能都读到「已购 0 张」，双双通过校验 → 限购失效。
     * 合并成一个脚本后，Redis 单线程执行保证串行，第二个请求必然读到第一个的结果。</p>
     */
    public static final RedisScript<Long> QUOTA_CHECK_AND_OCCUPY_SCRIPT = new DefaultRedisScript<>("""
            local quotaKey = KEYS[1]
            local ticketTypeId = ARGV[1]
            local quantity = tonumber(ARGV[2])
            local limitCount = tonumber(ARGV[3])
            local ttlSeconds = tonumber(ARGV[4])

            if quantity == nil or quantity <= 0 or limitCount == nil or limitCount <= 0 then
                return -1
            end

            local used = redis.call('HGET', quotaKey, ticketTypeId)
            used = used and tonumber(used) or 0

            -- 校验：已占用 + 本次数量 不得超过上限
            if used + quantity > limitCount then
                return 0
            end

            redis.call('HINCRBY', quotaKey, ticketTypeId, quantity)

            if ttlSeconds > 0 then
                local ttl = redis.call('TTL', quotaKey)
                if ttl < 0 then
                    redis.call('EXPIRE', quotaKey, ttlSeconds)
                end
            end

            return 1
            """, Long.class);

    // ==================================================================================
    //  脚本四：释放限购额度（取消 / 超时后归还额度）
    // ==================================================================================

    /**
     * 释放限购额度脚本。
     *
     * <p><b>KEYS[1]</b>：用户限购 Hash Key</p>
     * <p><b>ARGV[1]</b>：Hash field（票种ID）</p>
     * <p><b>ARGV[2]</b>：释放数量</p>
     *
     * <p><b>返回值</b>：释放后的已用数量（不小于 0）</p>
     *
     * <p><b>⚠️ 为什么用 HINCRBY 负数而不是 HDEL</b>：
     * 用户可能在同一场次预约了多个票种，HDEL 会把整个 field 删掉，
     * 导致其他票种的计数丢失。用负增量递减并做下界保护才是正确的。</p>
     */
    public static final RedisScript<Long> QUOTA_RELEASE_SCRIPT = new DefaultRedisScript<>("""
            local quotaKey = KEYS[1]
            local ticketTypeId = ARGV[1]
            local quantity = tonumber(ARGV[2])

            if quantity == nil or quantity <= 0 then
                return -1
            end

            local used = redis.call('HGET', quotaKey, ticketTypeId)
            if used == false then
                return 0
            end
            used = tonumber(used)

            -- 下界保护：释放量不能超过已用量，否则计数会变成负数
            if quantity > used then
                quantity = used
            end

            redis.call('HINCRBY', quotaKey, ticketTypeId, -quantity)

            return used - quantity
            """, Long.class);

    // ==================================================================================
    //  脚本五：固定窗口限流
    // ==================================================================================

    /**
     * 固定窗口限流脚本。
     *
     * <p><b>KEYS[1]</b>：限流计数 Key（Key 名内含时间戳，天然实现窗口滚动）</p>
     * <p><b>ARGV[1]</b>：窗口内允许的最大请求数</p>
     * <p><b>ARGV[2]</b>：Key 的 TTL（秒），通常等于窗口大小</p>
     *
     * <p><b>返回值</b>：1 放行 / 0 限流</p>
     *
     * <p><b>为什么用 Lua 而不是 INCR + EXPIRE 两条命令</b>：
     * 若先 INCR 再判断是否首次（决定要不要 EXPIRE），
     * 两条命令之间的窗口期如果服务重启，Key 会没有 TTL 而永久存在 ——
     * 该用户就会被<b>永久限流</b>。Lua 把两步合并，彻底消除这个风险。</p>
     */
    public static final RedisScript<Long> RATE_LIMIT_SCRIPT = new DefaultRedisScript<>("""
            local rateKey = KEYS[1]
            local maxCount = tonumber(ARGV[1])
            local ttlSeconds = tonumber(ARGV[2])

            local current = redis.call('INCR', rateKey)

            -- 仅首次计数时设置 TTL，避免每次都刷新窗口
            if current == 1 and ttlSeconds > 0 then
                redis.call('EXPIRE', rateKey, ttlSeconds)
            end

            if current > maxCount then
                return 0
            end

            return 1
            """, Long.class);

    // ==================================================================================
    //  脚本清单（便于启动时预热加载，避免首次请求时 SCRIPT LOAD 的延迟）
    // ==================================================================================

    /**
     * 全部脚本清单。
     * <p>可在应用启动时遍历该列表调用 {@code RedisTemplate.execute(script, emptyList())} 预热，
     * 让脚本提前 {@code SCRIPT LOAD} 到 Redis，消除首次调用的额外延迟。</p>
     */
    public static final List<RedisScript<Long>> ALL_SCRIPTS = List.of(
            STOCK_DEDUCT_SCRIPT,
            STOCK_ROLLBACK_SCRIPT,
            QUOTA_CHECK_AND_OCCUPY_SCRIPT,
            QUOTA_RELEASE_SCRIPT,
            RATE_LIMIT_SCRIPT
    );
}
