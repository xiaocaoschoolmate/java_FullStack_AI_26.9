package com.smartreserve.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import com.fasterxml.jackson.datatype.jsr310.deser.LocalDateDeserializer;
import com.fasterxml.jackson.datatype.jsr310.deser.LocalDateTimeDeserializer;
import com.fasterxml.jackson.datatype.jsr310.deser.LocalTimeDeserializer;
import com.fasterxml.jackson.datatype.jsr310.ser.LocalDateSerializer;
import com.fasterxml.jackson.datatype.jsr310.ser.LocalDateTimeSerializer;
import com.fasterxml.jackson.datatype.jsr310.ser.LocalTimeSerializer;
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;

/**
 * Jackson 序列化配置（Web 层）
 *
 * <p><b>职责</b>：定制 Spring MVC 使用的 {@link ObjectMapper}，
 * 解决「时间格式」与「Long 精度丢失」两个前后端交互的高频问题。</p>
 *
 * <p><b>一、为什么必须单独处理 Long 类型（最重要的一点）</b></p>
 * <ul>
 *   <li>本项目主键使用<b>雪花算法</b>生成的 64 位 Long（如 {@code 1859238472938472938}）。</li>
 *   <li>JavaScript 的 {@code Number} 类型遵循 IEEE 754 双精度浮点，
 *       <b>安全整数范围只有 ±2^53-1（约 9×10^15，16 位十进制数）</b>。</li>
 *   <li>雪花 ID 是 19 位十进制数，超过该范围 →
 *       前端拿到的 ID <b>末几位会被静默改写</b>，
 *       于是「根据 ID 查详情」接口会返回「数据不存在」或<b>查到别人的数据</b>。</li>
 *   <li><b>解决方案</b>：序列化时把 Long 转成 String。前端把它当字符串用（不做运算），
 *       需要比较时也按字符串比较，问题彻底消失。</li>
 * </ul>
 *
 * <p><b>二、为什么用 {@code Jackson2ObjectMapperBuilderCustomizer} 而不是直接定义 ObjectMapper Bean</b></p>
 * <ul>
 *   <li>直接定义 {@code @Bean ObjectMapper} 会<b>完全覆盖</b> Spring Boot 的自动配置，
 *       导致 {@code application.yml} 中的 {@code spring.jackson.*} 配置全部失效。</li>
 *   <li>{@code Jackson2ObjectMapperBuilderCustomizer} 是官方提供的「增量定制」入口，
 *       在自动配置的基础上追加定制，两者不冲突。</li>
 *   <li>这是「扩展而非替换」原则的典型体现，也是排查
 *       「为什么 yml 里的 jackson 配置不生效」这类问题的标准答案。</li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>JSR-310 时间类型</b>：{@code LocalDateTime} 等是 Java 8 引入的新时间 API。
 *       默认情况下 Jackson 会把它们序列化成数组（如 {@code [2026,9,16,18,30,0]}），
 *       必须注册 {@code JavaTimeModule} 并显式指定格式。</li>
 *   <li><b>{@code DateTimeFormatter} 是线程安全的</b>（不同于 {@code SimpleDateFormat}），
 *       所以可以放心定义为 {@code static final} 常量复用。</li>
 *   <li><b>{@code SimpleModule}</b>：Jackson 的模块机制，用于注册自定义序列化器/反序列化器。
 *       这里的做法是「针对特定类型注册序列化器」，比全局配置更精准。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Configuration
public class JacksonConfig {

    /**
     * 日期时间格式：{@code yyyy-MM-dd HH:mm:ss}
     */
    private static final String DATETIME_PATTERN = "yyyy-MM-dd HH:mm:ss";

    /**
     * 日期格式：{@code yyyy-MM-dd}
     */
    private static final String DATE_PATTERN = "yyyy-MM-dd";

    /**
     * 时间格式：{@code HH:mm:ss}
     */
    private static final String TIME_PATTERN = "HH:mm:ss";

    /**
     * 定制 Jackson 序列化规则。
     *
     * @return 定制器
     */
    @Bean
    public Jackson2ObjectMapperBuilderCustomizer jacksonCustomizer() {
        return builder -> {
            SimpleModule module = new SimpleModule();

            // ---------- 1. Long → String（防止前端 JS 精度丢失） ----------
            // ⚠️ 注意：这会影响所有 Long 字段，包括 total、count 等统计值。
            //    前端需要把它们当字符串处理；若确实需要数值运算，可在 VO 中改用 Integer 或 BigDecimal。
            module.addSerializer(Long.class, ToStringSerializer.instance);
            module.addSerializer(Long.TYPE, ToStringSerializer.instance);

            // ---------- 2. JSR-310 时间类型的序列化与反序列化 ----------
            // 序列化（Java 对象 → JSON）
            module.addSerializer(LocalDateTime.class,
                    new LocalDateTimeSerializer(DateTimeFormatter.ofPattern(DATETIME_PATTERN)));
            module.addSerializer(LocalDate.class,
                    new LocalDateSerializer(DateTimeFormatter.ofPattern(DATE_PATTERN)));
            module.addSerializer(LocalTime.class,
                    new LocalTimeSerializer(DateTimeFormatter.ofPattern(TIME_PATTERN)));

            // 反序列化（JSON → Java 对象）
            // ⚠️ 必须成对配置！只配序列化会导致前端提交时间字符串时反序列化失败
            module.addDeserializer(LocalDateTime.class,
                    new LocalDateTimeDeserializer(DateTimeFormatter.ofPattern(DATETIME_PATTERN)));
            module.addDeserializer(LocalDate.class,
                    new LocalDateDeserializer(DateTimeFormatter.ofPattern(DATE_PATTERN)));
            module.addDeserializer(LocalTime.class,
                    new LocalTimeDeserializer(DateTimeFormatter.ofPattern(TIME_PATTERN)));

            builder.modules(module);
        };
    }
}
