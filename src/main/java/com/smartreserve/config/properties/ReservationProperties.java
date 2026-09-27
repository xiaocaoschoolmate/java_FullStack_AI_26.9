package com.smartreserve.config.properties;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.validation.annotation.Validated;

/**
 * 预约业务配置属性
 *
 * <p><b>职责</b>：绑定 {@code application.yml} 中 {@code biz.reservation.*} 的配置项，
 * 把「业务规则参数」从硬编码中解放出来。</p>
 *
 * <p><b>一、为什么这些参数要配置化而不是写成常量</b></p>
 * <table border="1">
 *   <tr><th>参数</th><th>为什么会变</th></tr>
 *   <tr><td>pay-timeout-minutes</td>
 *       <td>运营可能根据支付成功率调整超时时间（15 分钟 → 10 分钟能提高库存周转）</td></tr>
 *   <tr><td>default-per-user-limit</td>
 *       <td>不同活动限购策略不同（演唱会 2 张、疫苗 1 张）</td></tr>
 *   <tr><td>rate-limit-per-user-per-second</td>
 *       <td>压测后需要根据真实容量调整限流阈值</td></tr>
 * </table>
 * <p><b>判断标准</b>：会随「运营策略 / 压测结果 / 环境」而变的 → 配置；
 * 纯粹的技术约定（如 MDC 的 key 名）→ 常量。</p>
 *
 * <p><b>二、{@code @Validated} + JSR-380 校验（配置校验的最佳实践）</b></p>
 * <ul>
 *   <li>配置文件写错（如把超时时间写成 {@code 0} 或负数）是常见的低级事故。</li>
 *   <li>加 {@code @Validated} 后，Spring 在<b>启动时</b>就会校验这些字段，
 *       不合法直接启动失败（fail-fast），而不是等到运行时才暴露问题。</li>
 *   <li>⚠️ 这比「运行时校验」有价值得多：启动期失败不会影响线上用户，
 *       而运行期失败意味着已经有一批用户遇到了错误。</li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li>{@code @Min} / {@code @Max} / {@code @NotNull} 是 JSR-380（Bean Validation 2.0）注解，
 *       由 Hibernate Validator 提供实现（已通过 spring-boot-starter-validation 引入）。</li>
 *   <li><b>默认值策略</b>：字段直接赋初值（如 {@code = 15}）。
 *       这样即使 yml 里漏配，也有合理默认值，不会因为漏配导致 NPE。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@Validated
@Component
@ConfigurationProperties(prefix = "biz.reservation")
public class ReservationProperties {

    /**
     * 支付超时时间（分钟）。
     * <p>对应状态机：{@code 10 PENDING_PAY → 60 TIMEOUT_CLOSED}。</p>
     * <p>⚠️ 该值必须与 MQ 延时队列的 TTL 一致，否则「延时消息触发的时间」
     * 与「定时兜底扫描的时间」会错位。</p>
     */
    @Min(value = 1, message = "支付超时时间不能小于 1 分钟")
    @Max(value = 1440, message = "支付超时时间不能超过 24 小时")
    private int payTimeoutMinutes = 15;

    /**
     * 每人每场次默认限购数。
     * <p>可被 {@code t_session.per_user_limit} 或 {@code t_ticket_type.per_user_limit} 覆盖。</p>
     */
    @Min(value = 1, message = "限购数不能小于 1")
    @Max(value = 10, message = "限购数不能超过 10")
    private int defaultPerUserLimit = 2;

    /**
     * 候补递补后的支付时限（分钟）。
     * <p>候补用户被通知后必须在该时限内支付，否则名额顺延给下一位。</p>
     */
    @Min(value = 1, message = "候补支付时限不能小于 1 分钟")
    @Max(value = 60, message = "候补支付时限不能超过 60 分钟")
    private int waitlistPayTimeoutMinutes = 5;

    /**
     * 单用户每秒最大请求数（限流阈值）。
     * <p>⚠️ 该值应基于压测结果设定，而不是拍脑袋。
     * 设太小会误伤正常用户，设太大则失去保护意义。</p>
     */
    @Min(value = 1, message = "限流阈值不能小于 1")
    private int rateLimitPerUserPerSecond = 5;

    /**
     * 放票前多少秒开始预热缓存。
     * <p>预热内容包括：票种库存写入 Redis、场次详情缓存、
     * 限购规则加载。预热完成才允许放票，避免「带病放票」。</p>
     */
    @Min(value = 0, message = "预热提前量不能为负数")
    private int stockPreheatAheadSeconds = 60;

    /**
     * 是否开启模拟支付。
     * <p>⚠️ <b>生产环境必须为 false</b>，否则会出现「未真实付款却出票」的严重问题。
     * 该开关在 {@code application-prod.yml} 中被显式覆盖为 false。</p>
     */
    @NotNull(message = "模拟支付开关不能为空")
    private Boolean mockPaymentEnabled = true;
}
