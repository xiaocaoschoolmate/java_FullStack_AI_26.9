package com.smartreserve.config;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.PropertyAccessor;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.jsontype.impl.LaissezFaireSubTypeValidator;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import lombok.extern.slf4j.Slf4j;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.redisson.config.SingleServerConfig;
import org.springframework.boot.autoconfigure.data.redis.RedisProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.GenericJackson2JsonRedisSerializer;
import org.springframework.data.redis.serializer.StringRedisSerializer;
import org.springframework.util.StringUtils;

/**
 * Redis 配置
 *
 * <p><b>职责</b>：装配两类 Redis 客户端 —— ① Spring 的 {@link RedisTemplate}（通用缓存操作）；
 * ② Redisson 的 {@link RedissonClient}（分布式锁、限流器）。</p>
 *
 * <p><b>一、核心设计决策：为什么必须自定义序列化器</b></p>
 * <p>Spring Boot 默认的 {@code RedisTemplate} 使用 {@code JdkSerializationRedisSerializer}，
 * 会带来三个严重问题：</p>
 * <table border="1">
 *   <tr><th>问题</th><th>具体表现</th><th>后果</th></tr>
 *   <tr><td>可读性为零</td><td>Key 和 Value 都是二进制乱码（如 {@code \xac\xed\x00\x05t\x00}）</td>
 *       <td>运维用 redis-cli 排查问题时完全看不懂</td></tr>
 *   <tr><td>体积膨胀</td><td>JDK 序列化会写入类名、serialVersionUID 等元信息</td>
 *       <td>同样一个订单对象，JDK 序列化后可能比 JSON 大 3~5 倍，浪费内存</td></tr>
 *   <tr><td>跨语言不可用</td><td>其他语言无法解析 Java 的序列化格式</td>
 *       <td>前端直连、数据迁移、多语言服务共享缓存都不可能</td></tr>
 * </table>
 * <p><b>解决方案</b>：Key 用 {@code StringRedisSerializer}（可读），
 * Value 用 {@code GenericJackson2JsonRedisSerializer}（JSON 格式，体积小、跨语言）。</p>
 *
 * <p><b>二、为什么 {@code GenericJackson2JsonRedisSerializer} 要开 {@code activateDefaultTyping}</b></p>
 * <ul>
 *   <li>不开类型信息时，反序列化只能得到 {@code LinkedHashMap}，
 *       无法还原成原始对象（因为 JSON 本身不携带类型）。</li>
 *   <li>开启 {@code activateDefaultTyping} 后，JSON 里会多一个 {@code @class} 字段记录类型，
 *       反序列化时就能精确还原。</li>
 *   <li>⚠️ <b>安全警告</b>：开启默认类型信息存在反序列化漏洞风险（攻击者构造恶意 {@code @class}）。
 *       本项目用 {@code LaissezFaireSubTypeValidator} 仅为简化演示；
 *       <b>生产环境应改用白名单校验器</b>
 *       （{@code BasicPolymorphicTypeValidator.builder().allowIfSubType("com.smartreserve.").build()}），
 *       或干脆不开启类型信息、由调用方显式指定目标类型。</li>
 * </ul>
 *
 * <p><b>三、为什么 Redisson 用「核心包 + 手工构造」而不是 starter</b></p>
 * <ul>
 *   <li>{@code redisson-spring-boot-starter} 会接管 Spring 的 Redis 自动配置、
 *       覆盖 {@code RedisTemplate}，并且与 Spring Boot 版本强绑定。</li>
 *   <li>它还会让 {@code spring.data.redis.*} 配置部分失效，
 *       造成「配了连接池但没生效」的排查困境。</li>
 *   <li>手工构造 {@code RedissonClient} 只用了 20 行代码，但控制权完全在自己手里，
 *       也避免了「Lettuce 与 Redisson 双客户端配置打架」的经典问题。</li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>Lettuce vs Jedis</b>：Spring Boot 2.x 起默认 Lettuce。
 *       Lettuce 基于 Netty，<b>连接是线程安全的</b>（多个线程共享一个连接），
 *       所以「连接池」在 Lettuce 中主要用于「多路复用下的并发连接」而非「每线程一连接」。</li>
 *   <li><b>Redisson 单机模式配置</b>：{@code useSingleServer()} 表示单节点；
 *       生产集群应改用 {@code useClusterServers()}。</li>
 *   <li><b>编解码器</b>：Redisson 默认用 {@code Kryo5Codec}（二进制，性能最好）。
 *       若希望 Redis 里的数据可读，可换成 {@code JsonJacksonCodec}，
 *       代价是序列化开销略高。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Configuration
public class RedisConfig {

    /**
     * 自定义 RedisTemplate。
     *
     * <p>⚠️ {@code @Bean} 方法名 {@code redisTemplate} 会覆盖 Spring Boot 自动配置的默认实例，
     * 这样业务代码注入 {@code RedisTemplate<String, Object>} 时拿到的就是本实例。</p>
     *
     * @param connectionFactory Spring 自动配置的连接工厂（由 spring.data.redis.* 驱动）
     * @return 配置好序列化器的 RedisTemplate
     */
    @Bean
    public RedisTemplate<String, Object> redisTemplate(RedisConnectionFactory connectionFactory) {
        RedisTemplate<String, Object> template = new RedisTemplate<>();
        template.setConnectionFactory(connectionFactory);

        // ---------- Key 序列化器：String（保证 Key 在 redis-cli 中可读） ----------
        StringRedisSerializer stringSerializer = new StringRedisSerializer();
        template.setKeySerializer(stringSerializer);
        template.setHashKeySerializer(stringSerializer);

        // ---------- Value 序列化器：JSON（体积小、跨语言、可读） ----------
        GenericJackson2JsonRedisSerializer jsonSerializer = buildJsonSerializer();
        template.setValueSerializer(jsonSerializer);
        template.setHashValueSerializer(jsonSerializer);

        // ---------- 默认序列化器（兜底，如 opsForZSet 等未显式设置的场景） ----------
        template.setDefaultSerializer(jsonSerializer);

        // ⚠️ 必须调用：让上面的配置生效。不调用会静默使用默认的 JDK 序列化
        template.afterPropertiesSet();

        log.info("[Redis] RedisTemplate 初始化完成：Key=String，Value=JSON");
        return template;
    }

    /**
     * 构建 JSON 序列化器。
     *
     * <p><b>为什么要单独构造 ObjectMapper 而不是复用 Spring MVC 的那个</b>：
     * Web 层的 ObjectMapper 经过 {@code Jackson2ObjectMapperBuilder} 定制
     * （如 {@code NON_NULL}、日期格式），它<b>没有开启默认类型信息</b>，
     * 直接拿来序列化到 Redis 会导致反序列化时丢失类型。两者的诉求不同，必须分开。</p>
     *
     * @return JSON 序列化器
     */
    private GenericJackson2JsonRedisSerializer buildJsonSerializer() {
        ObjectMapper objectMapper = new ObjectMapper();

        // 允许访问所有字段（包括 private），避免实体没有 getter 时序列化为空
        objectMapper.setVisibility(PropertyAccessor.ALL, JsonAutoDetect.Visibility.ANY);

        // 注册 Java 8 时间模块，否则 LocalDateTime 序列化会报错
        // ⚠️ 关闭 WRITE_DATES_AS_TIMESTAMPS 让时间输出为 ISO 字符串而非数字数组
        objectMapper.registerModule(new JavaTimeModule());
        objectMapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

        // 开启默认类型信息：JSON 中会写入 @class 字段，反序列化时精确还原类型
        // ⚠️ 安全提示见类注释，生产应换白名单校验器
        objectMapper.activateDefaultTyping(
                LaissezFaireSubTypeValidator.instance,
                ObjectMapper.DefaultTyping.NON_FINAL,
                JsonTypeInfo.As.PROPERTY
        );

        return new GenericJackson2JsonRedisSerializer(objectMapper);
    }

    /**
     * Redisson 客户端 —— 提供分布式锁、限流器等 RedisTemplate 不具备的能力。
     *
     * <p><b>为什么不直接用 RedisTemplate 实现分布式锁</b>：
     * 自己实现需要处理「加锁原子性、锁续期（看门狗）、可重入、解锁原子性、
     * 锁超时误删他人锁」等一系列细节，任何一个处理不当都会导致
     * 「锁失效 → 数据错乱」。Redisson 已经把这些坑全部填好。</p>
     *
     * @param redisProperties Spring Boot 自动绑定的 redis 配置（读 spring.data.redis.*）
     * @return Redisson 客户端
     */
    @Bean(destroyMethod = "shutdown")
    public RedissonClient redissonClient(RedisProperties redisProperties) {
        Config config = new Config();

        String address = String.format("redis://%s:%d",
                redisProperties.getHost(), redisProperties.getPort());

        SingleServerConfig serverConfig = config.useSingleServer()
                .setAddress(address)
                .setDatabase(redisProperties.getDatabase())
                // 连接超时：抢票链路要求快速失败，不能等太久
                .setConnectTimeout(3000)
                // 命令超时：同样要短，避免线程被长时间挂起
                .setTimeout(3000)
                // 失败重试次数与间隔：Redis 短暂抖动时自动重试
                .setRetryAttempts(3)
                .setRetryInterval(1000)
                // 连接池：高并发下需要足够的连接
                .setConnectionPoolSize(64)
                .setConnectionMinimumIdleSize(16);

        if (StringUtils.hasText(redisProperties.getPassword())) {
            serverConfig.setPassword(redisProperties.getPassword());
        }

        RedissonClient client = Redisson.create(config);
        log.info("[Redis] Redisson 客户端初始化完成：address={}, database={}",
                address, redisProperties.getDatabase());
        return client;
    }
}
