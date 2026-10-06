package com.smartreserve.common.util;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Redis 通用操作工具类 封装 {@link RedisTemplate} 的常用操作，统一 Key 前缀处理与异常语义
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li>{@code DefaultRedisScript} 会在首次执行时用 {@code SCRIPT LOAD} 把脚本加载到
 *       Redis 并缓存 SHA1，后续用 {@code EVALSHA} 执行（省去每次传输脚本正文的开销）。</li>
 *   <li>{@code RedisTemplate.execute(script, keys, args...)} 的返回值类型必须与脚本
 *       {@code return} 的值类型匹配，否则会抛类型转换异常。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RedisUtil {

    private final RedisTemplate<String, Object> redisTemplate;

    /**
     * {@code SCAN} 每批返回的建议条数。
     * <p>⚠️ 这只是<b>建议值</b>，Redis 实际每批返回多少不保证 ——
     * 不能拿它当「一次扫描的总量上限」用。</p>
     */
    private static final long SCAN_BATCH_SIZE = 200;

    // ==================================================================================
    //  一、String 类型操作
    // ==================================================================================

    /**
     * 设置缓存（无过期时间）。
     *
     * <p>⚠️ <b>慎用无 TTL 的写入</b>：本项目 Redis 配置为 {@code noeviction} 策略，
     * 没有 TTL 的 Key 永远不会被回收，写满内存后全站写入失败。
     * 除非是明确长期存在的配置类数据，否则一律用带 TTL 的重载。</p>
     *
     * @param key   键
     * @param value 值
     */
    public void set(String key, Object value) {
        redisTemplate.opsForValue().set(key, value);
    }

    /**
     * 设置缓存并指定过期时间。
     *
     * @param key     键
     * @param value   值
     * @param timeout 过期时间
     * @param unit    时间单位
     */
    public void set(String key, Object value, long timeout, TimeUnit unit) {
        redisTemplate.opsForValue().set(key, value, timeout, unit);
    }

    /**
     * 设置缓存并指定过期秒数（最常用的重载）。
     *
     * @param key     键
     * @param value   值
     * @param seconds 过期秒数
     */
    public void set(String key, Object value, long seconds) {
        redisTemplate.opsForValue().set(key, value, seconds, TimeUnit.SECONDS);
    }

    /**
     * <b>写入数值型计数器</b> —— 库存预扣等 Lua 脚本依赖它。
     *
     * <p><b>⚠️ 为什么必须单独提供这个方法（极其隐蔽的坑）</b></p>
     * <p>本项目的 RedisTemplate 使用 {@code GenericJackson2JsonRedisSerializer} 序列化 Value，
     * 它对不同类型的行为<b>完全不同</b>：</p>
     * <table border="1">
     *   <tr><th>Java 值</th><th>Redis 中实际存储</th><th>Lua {@code tonumber()} 结果</th></tr>
     *   <tr><td>{@code Integer 260}</td><td>{@code 260}</td>
     *       <td>✅ {@code 260}</td></tr>
     *   <tr><td>{@code String "260"}</td><td>{@code "260"}（<b>带引号</b>）</td>
     *       <td>❌ {@code nil}（因为实际是 {@code "\"260\""}）</td></tr>
     * </table>
     * <p><b>后果</b>：如果误用 {@code set(key, "260", ttl)} 写入库存，
     * 库存预扣脚本里的 {@code tonumber(currentStock)} 会返回 {@code nil}，
     * 后续的 {@code currentStock < quantity} 比较会抛
     * {@code attempt to compare nil with number} 错误 ——
     * <b>整个抢票接口直接 500，而且日志里只有一行 Lua 报错，极难定位</b>。</p>
     *
     * <p>因此这里提供语义明确的方法，并在实现上强制走 {@code long} 类型。</p>
     *
     * @param key        键
     * @param value      数值
     * @param ttlSeconds 过期秒数
     */
    public void setCounter(String key, long value, long ttlSeconds) {
        // ⚠️ 装箱成 Long 后写入，Jackson 会序列化为「不带引号的数字」
        redisTemplate.opsForValue().set(key, (Long) value, ttlSeconds, TimeUnit.SECONDS);
    }

    /**
     * 读取数值型计数器。
     *
     * <p>⚠️ 与 {@link #get(String)} 的区别：本方法会把结果统一转成 {@code Long}，
     * 避免调用方拿到 {@code Integer} 后强转 {@code Long} 抛
     * {@code ClassCastException}（Jackson 反序列化小整数时返回 Integer）。</p>
     *
     * @param key 键
     * @return 数值，不存在时返回 null
     */
    public Long getCounter(String key) {
        Object value = redisTemplate.opsForValue().get(key);
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            return number.longValue();
        }
        try {
            return Long.parseLong(value.toString());
        } catch (NumberFormatException e) {
            log.warn("[Redis] 计数器值非法，无法转为数字: key={}, value={}", key, value);
            return null;
        }
    }

    /**
     * 获取缓存。
     *
     * @param key 键
     * @return 值，不存在时返回 null
     */
    public Object get(String key) {
        return redisTemplate.opsForValue().get(key);
    }

    /**
     * 获取缓存并转换为指定类型。
     *
     * <p>⚠️ 注意：由于使用了 JSON 序列化，反序列化后的实际类型可能是
     * {@code LinkedHashMap}（当泛型信息丢失时）。
     * 对于复杂对象，建议使用 {@code JSONUtil.toBean} 做二次转换。</p>
     *
     * @param key  键
     * @param type 目标类型
     * @param <T>  类型参数
     * @return 值，不存在时返回 null
     */
    @SuppressWarnings("unchecked")
    public <T> T get(String key, Class<T> type) {
        Object value = redisTemplate.opsForValue().get(key);
        return value == null ? null : (T) value;
    }

    /**
     * <b>SETNX + EXPIRE 的原子版本</b> —— 幂等设计的核心方法。
     *
     * <p><b>为什么必须用一条命令而不是先 SETNX 再 EXPIRE</b>：
     * 两条命令之间存在时间窗口，若服务在 SETNX 成功后、EXPIRE 执行前宕机，
     * 这个 Key 就变成永不过期的「僵尸 Key」，最终写满内存。
     * Spring Data Redis 的 {@code setIfAbsent(key, value, timeout, unit)}
     * 底层是一条 {@code SET key value NX EX seconds} 命令，天然原子。</p>
     *
     * @param key     键
     * @param value   值
     * @param seconds 过期秒数
     * @return true 表示设置成功（即首次请求）；false 表示已存在（重复请求）
     */
    public Boolean setIfAbsent(String key, Object value, long seconds) {
        return redisTemplate.opsForValue().setIfAbsent(key, value, seconds, TimeUnit.SECONDS);
    }

    /**
     * 仅在 Key 存在时设置值（保留原 TTL）。
     *
     * @param key   键
     * @param value 值
     * @return true 表示设置成功
     */
    public Boolean setIfPresent(String key, Object value) {
        return redisTemplate.opsForValue().setIfPresent(key, value);
    }

    /**
     * 原子递增。
     *
     * @param key   键
     * @param delta 增量
     * @return 递增后的值
     */
    public Long increment(String key, long delta) {
        return redisTemplate.opsForValue().increment(key, delta);
    }

    /**
     * 原子递减。
     * <p>⚠️ 用于库存扣减时，<b>必须配合 Lua 脚本</b>（先判断再扣减），
     * 单独调用 DECR 会导致库存扣成负数。</p>
     *
     * @param key   键
     * @param delta 减量
     * @return 递减后的值
     */
    public Long decrement(String key, long delta) {
        return redisTemplate.opsForValue().decrement(key, delta);
    }

    // ==================================================================================
    //  二、通用 Key 操作
    // ==================================================================================

    /**
     * 判断 Key 是否存在。
     *
     * @param key 键
     * @return true 表示存在
     */
    public Boolean hasKey(String key) {
        return redisTemplate.hasKey(key);
    }

    /**
     * 删除单个 Key。
     *
     * @param key 键
     * @return true 表示删除成功
     */
    public Boolean delete(String key) {
        return redisTemplate.delete(key);
    }

    /**
     * 批量删除 Key。
     *
     * @param keys 键集合
     * @return 实际删除的数量
     */
    public Long delete(Collection<String> keys) {
        return redisTemplate.delete(keys);
    }

    /**
     * <b>按模式扫描 Key</b>（用 {@code SCAN}，<b>绝不用 {@code KEYS}</b>）。
     *
     * <p><b>⚠️ 为什么必须 {@code SCAN} 而不是 {@code KEYS}</b>：
     * {@code KEYS pattern} 会一次性遍历整个 keyspace，
     * 而 Redis 是<b>单线程</b>执行命令的 —— 几十万 Key 的实例上会卡住数秒，
     * 期间所有业务请求全部排队。{@code SCAN} 是游标式渐进遍历，
     * 每批只返回少量 Key，不会长时间阻塞。</p>
     *
     * <p><b>⚠️ 使用前先估算「扫出来的量级」</b>：
     * 本方法把结果<b>全部收集到 List 后返回</b>，
     * 适合「前缀明确、数量可控」的场景（如 {@code stock:*} 通常几千个）。
     * 若要扫百万级 Key，应改成「边扫边处理」的回调式接口，避免 List 撑爆内存。</p>
     *
     * <p><b>⚠️ {@code SCAN} 不保证不重复返回</b>（rehash 期间可能重复），
     * 调用方需能容忍重复 —— 对「删除孤儿 Key」这类幂等操作无影响。</p>
     *
     * @param pattern 匹配模式，如 {@code "stock:*"}
     * @return 匹配到的 Key 列表（可能含重复项）
     */
    public List<String> scan(String pattern) {
        return redisTemplate.execute((RedisCallback<List<String>>) connection -> {
            List<String> keys = new ArrayList<>();
            ScanOptions options = ScanOptions.scanOptions()
                    .match(pattern)
                    .count(SCAN_BATCH_SIZE)
                    .build();
            try (Cursor<byte[]> cursor = connection.scan(options)) {
                while (cursor.hasNext()) {
                    keys.add(new String(cursor.next(), StandardCharsets.UTF_8));
                }
            }
            return keys;
        });
    }

    /**
     * 设置 Key 过期时间。
     *
     * @param key     键
     * @param seconds 过期秒数
     * @return true 表示设置成功（Key 不存在时返回 false）
     */
    public Boolean expire(String key, long seconds) {
        return redisTemplate.expire(key, seconds, TimeUnit.SECONDS);
    }

    /**
     * 获取 Key 剩余存活时间。
     *
     * @param key 键
     * @return 剩余秒数；-1 表示永不过期；-2 表示 Key 不存在
     */
    public Long getExpire(String key) {
        return redisTemplate.getExpire(key, TimeUnit.SECONDS);
    }

    // ==================================================================================
    //  三、Hash 类型操作（用户限购计数用）
    // ==================================================================================

    /**
     * Hash 字段原子递增 —— <b>用户限购计数的核心操作</b>。
     *
     * <p><b>为什么用 Hash 而不是 Set</b>：限购规则是「每人每场次最多 2 张」，
     * 需要<b>计数</b>而非仅判断「是否买过」。Hash 的 {@code HINCRBY} 是原子操作，
     * 且能按票种维度独立计数（field = ticketTypeId）。</p>
     *
     * @param key   键
     * @param field 字段（通常是票种ID）
     * @param delta 增量
     * @return 递增后的值
     */
    public Long hashIncrement(String key, String field, long delta) {
        return redisTemplate.opsForHash().increment(key, field, delta);
    }

    /**
     * 获取 Hash 字段值。
     *
     * @param key   键
     * @param field 字段
     * @return 字段值，不存在时返回 null
     */
    public Object hashGet(String key, String field) {
        return redisTemplate.opsForHash().get(key, field);
    }

    /**
     * 设置 Hash 字段值。
     *
     * @param key   键
     * @param field 字段
     * @param value 值
     */
    public void hashPut(String key, String field, Object value) {
        redisTemplate.opsForHash().put(key, field, value);
    }

    /**
     * 获取整个 Hash。
     *
     * @param key 键
     * @return 字段-值映射，不存在时返回空 Map
     */
    public Map<Object, Object> hashGetAll(String key) {
        return redisTemplate.opsForHash().entries(key);
    }

    /**
     * 删除 Hash 字段。
     *
     * @param key    键
     * @param fields 字段列表
     * @return 实际删除的数量
     */
    public Long hashDelete(String key, Object... fields) {
        return redisTemplate.opsForHash().delete(key, fields);
    }

    // ==================================================================================
    //  四、ZSet 类型操作（候补队列用）
    // ==================================================================================

    /**
     * 加入有序集合 —— <b>候补入队的核心操作</b>。
     *
     * <p><b>为什么用 ZSet 而不是 List</b>：候补需要「按加入时间排序 + 取队首」，
     * 同时必须<b>去重</b>（同一用户不能重复候补）。ZSet 的 member 天然唯一，
     * score 存时间戳即可实现排序。List 无法去重，且取中间元素效率低。</p>
     *
     * @param key    键
     * @param value  成员（通常是 userId）
     * @param score  分值（通常是毫秒时间戳，保证先后顺序）
     * @return true 表示新增成功；false 表示成员已存在（score 被更新）
     */
    public Boolean zAdd(String key, Object value, double score) {
        return redisTemplate.opsForZSet().add(key, value, score);
    }

    /**
     * 弹出分值最小的成员 —— <b>候补递补的核心操作</b>。
     *
     * <p>{@code ZPOPMIN} 是原子操作，O(logN) 复杂度。
     * 相比「先 ZRANGE 查询队首，再 ZREM 删除」的两步操作，
     * 它不会出现「两个线程取到同一用户」的并发问题。</p>
     *
     * <p>⚠️ <b>{@code ZPOPMIN} 需要 Redis 5.0+</b>。
     * 若使用更低版本（如本机测试环境的 3.2），请改用
     * {@link #zPopMinWithLock(String)} —— 它用「两步操作 + 分布式锁」实现相同语义。</p>
     *
     * @param key 键
     * @return 被弹出的成员，队列为空时返回 null
     */
    public Object zPopMin(String key) {
        return redisTemplate.opsForZSet().popMin(key);
    }

    /**
     * <b>兼容 Redis 3.2 的 ZSet 出队</b> —— 用两步操作 + 调用方持有的分布式锁实现。
     *
     * <p><b>一、为什么需要这个方法（技术原理）</b></p>
     * <table border="1">
     *   <tr><th>命令</th><th>引入版本</th><th>语义</th></tr>
     *   <tr><td>{@code ZRANGE key 0 0}</td><td>Redis 1.2</td>
     *       <td>返回排名 0~0 的成员（即分值最小的那个），<b>不删除</b></td></tr>
     *   <tr><td>{@code ZREM key member}</td><td>Redis 1.2</td><td>删除指定成员</td></tr>
     *   <tr><td>{@code ZPOPMIN key}</td><td><b>Redis 5.0</b></td>
     *       <td>「取出并删除」分值最小的成员，<b>单命令原子</b></td></tr>
     * </table>
     *
     * <p><b>二、⚠️ 两步操作为什么必须配分布式锁（业务边界）</b></p>
     * <pre>
     *   ❌ 无锁时的并发问题（两个线程同时递补）：
     *      线程A: ZRANGE waitlist 0 0  →  取到 userId=10001
     *      线程B: ZRANGE waitlist 0 0  →  也取到 userId=10001   ← 都取到同一个人
     *      线程A: ZREM waitlist 10001  →  删除成功
     *      线程B: ZREM waitlist 10001  →  删除 0 条（已被删）
     *      线程A: 为 10001 生成订单，预扣 1 张库存
     *      线程B: 也为 10001 生成订单，又预扣 1 张库存
     *      → 同一个候补用户拿到两个名额，而库存只该扣 1 张 → 超卖
     *
     *   ✅ 持有锁后（本项目）：
     *      调用方先获取 lock:waitlist:{sid}:{ttid}，再调用本方法。
     *      两个线程串行执行，第二个线程进入时队列已空或队首已换人 → 安全。
     * </pre>
     * <p><b>关键设计</b>：把「锁」的获取交给调用方（Service 层），
     * 而不是在工具方法内部加锁。原因是「一次递补可能涉及多个 Redis 操作 + DB 写入」，
     * 锁必须覆盖<b>整个业务动作</b>，而不只是这一次 ZSet 出队。</p>
     *
     * <p><b>三、⚠️ 那为什么还保留 {@code zPopMin}（并发扩大 10 倍会怎样）</b></p>
     * <ul>
     *   <li>本方法有 <b>2 次网络往返</b>（ZRANGE + ZREM），
     *       而 {@code ZPOPMIN} 只有 <b>1 次</b>。QPS 高时差异明显。</li>
     *   <li>但候补递补的触发条件是「库存回补」（取消/超时/退款），
     *       频率远低于抢票。以本项目的量级，2 次往返完全可接受。</li>
     *   <li><b>并发扩大 10 倍时会先出什么问题</b>：不是 Redis 往返次数，
     *       而是<b>分布式锁成为瓶颈</b> ——
     *       所有递补请求串行化，若单次递补耗时 20ms，理论上限就是 50 TPS。
     *       届时应改用 {@code ZPOPMIN}（去掉锁）+ 只对「生成订单」这一步加乐观锁，
     *       把串行范围缩小到最小。</li>
     * </ul>
     *
     * @param key 键
     * @return 被出队的成员，队列为空时返回 null
     */
    public Object zPopMinWithLock(String key) {
        // 第一步：取队首（不删除）
        Set<Object> head = redisTemplate.opsForZSet().range(key, 0, 0);
        if (head == null || head.isEmpty()) {
            return null;
        }
        Object member = head.iterator().next();

        // 第二步：删除。⚠️ 返回 0 说明已被其他线程删除，本次出队作废
        Long removed = redisTemplate.opsForZSet().remove(key, member);
        if (removed == null || removed == 0) {
            log.warn("[ZSet出队] 队首已被其他线程取走，本次出队作废: key={}", key);
            return null;
        }
        return member;
    }

    /**
     * 获取指定排名范围的成员及其分值。
     *
     * <p>用于「查看候补队列前 N 位」的展示场景。</p>
     *
     * @param key   键
     * @param start 起始排名（从 0 开始）
     * @param end   结束排名（含）
     * @return 成员 → 分值的映射，队列为空时返回空 Map
     */
    public Map<Object, Double> zRangeWithScores(String key, long start, long end) {
        Set<org.springframework.data.redis.core.ZSetOperations.TypedTuple<Object>> tuples =
                redisTemplate.opsForZSet().rangeWithScores(key, start, end);
        if (tuples == null || tuples.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<Object, Double> result = new java.util.LinkedHashMap<>(tuples.size());
        for (org.springframework.data.redis.core.ZSetOperations.TypedTuple<Object> tuple : tuples) {
            result.put(tuple.getValue(), tuple.getScore());
        }
        return result;
    }

    /**
     * 获取指定排名范围的成员（不删除）。
     *
     * @param key   键
     * @param start 起始排名（从 0 开始）
     * @param end   结束排名（含）
     * @return 成员集合
     */
    public Set<Object> zRange(String key, long start, long end) {
        return redisTemplate.opsForZSet().range(key, start, end);
    }

    /**
     * 获取成员的分值（排名序号）。
     *
     * @param key   键
     * @param value 成员
     * @return 分值，成员不存在时返回 null
     */
    public Double zScore(String key, Object value) {
        return redisTemplate.opsForZSet().score(key, value);
    }

    /**
     * 获取集合大小。
     *
     * @param key 键
     * @return 成员数量
     */
    public Long zCard(String key) {
        return redisTemplate.opsForZSet().zCard(key);
    }

    /**
     * 获取成员在 ZSet 中的排名（从 0 开始，按 score 升序）。
     *
     * <p><b>为什么 ZSet 适合做「排队位次查询」</b>：
     * {@code ZRANK} 的时间复杂度是 <b>O(logN)</b>。
     * 若用 List 实现队列，「查我排第几」需要遍历整个列表（O(N)），
     * 10 万人的队列每次查询要遍历 10 万个元素 —— 完全不可用。</p>
     *
     * <p>⚠️ 调用方拿到的是<b>从 0 开始</b>的排名，展示给用户时要 +1。</p>
     *
     * @param key   键
     * @param value 成员
     * @return 排名（从 0 开始），成员不存在时返回 null
     */
    public Long zRank(String key, Object value) {
        return redisTemplate.opsForZSet().rank(key, value);
    }

    /**
     * 移除成员。
     *
     * @param key    键
     * @param values 成员列表
     * @return 实际移除的数量
     */
    public Long zRemove(String key, Object... values) {
        return redisTemplate.opsForZSet().remove(key, values);
    }

    // ==================================================================================
    //  五、Lua 脚本执行（库存预扣的关键）
    // ==================================================================================

    /**
     * 执行 Lua 脚本
     *
     * <p><b>为什么库存预扣必须用 Lua</b>：</p>  原子性
     * <pre>
     *   ❌ 错误做法（存在并发窗口）：
     *      Long stock = get(stockKey);          // 线程A、B 都读到 1
     *      if (stock > 0) { decrement(...); }   // 两个线程都扣 → 库存变 -1（超卖）
     *
     *   ✅ 正确做法（Lua 原子执行）：
     *      local stock = redis.call('GET', KEYS[1])
     *      if tonumber(stock) >= tonumber(ARGV[1]) then
     *          redis.call('DECRBY', KEYS[1], ARGV[1])
     *          return 1
     *      end
     *      return 0
     *      -- Redis 单线程执行脚本，中间不会被其他命令插入 → 天然原子
     * </pre>
     *
     * <p>⚠️ <b>Lua 脚本编写注意事项</b>：</p>
     * <ol>
     *   <li>脚本内所有 Key 必须通过 {@code KEYS[]} 传入，不要硬编码 ——
     *       否则 Redis Cluster 无法正确路由分片。</li>
     *   <li>脚本必须<b>短小且无循环</b>：Redis 执行 Lua 时会阻塞整个实例，
     *       慢脚本会拖垮所有请求。</li>
     *   <li>不要用 {@code redis.call('KEYS', '*')} 这类全库扫描命令。</li>
     *   <li>返回类型要固定（如统一返回整数），避免类型判断分支。</li>
     * </ol>
     *
     * <p>⚠️ <b>参数类型为什么是 {@code RedisScript<T>} 而不是 {@code DefaultRedisScript<T>}</b>：
     * 常量类中声明的脚本类型是接口 {@code RedisScript<Long>}。
     * 若形参写成实现类 {@code DefaultRedisScript<T>}，
     * 调用时必须做显式向下转型，非常别扭。
     * <b>「面向接口编程」在方法签名上同样适用。</b></p>
     *
     * @param script 已编译的脚本对象（建议在常量类中定义为 static final，避免重复编译）
     * @param keys   KEYS 参数列表
     * @param args   ARGV 参数列表
     * @param <T>    返回值类型
     * @return 脚本执行结果
     */
    public <T> T executeLua(RedisScript<T> script, List<String> keys, Object... args) {
        return redisTemplate.execute(script, keys, args);
    }

    /**
     * 执行 Lua 脚本（无 Key 版本）。
     *
     * @param script 已编译的脚本对象
     * @param args   ARGV 参数列表
     * @param <T>    返回值类型
     * @return 脚本执行结果
     */
    public <T> T executeLua(RedisScript<T> script, Object... args) {
        return redisTemplate.execute(script, Collections.emptyList(), args);
    }
}
