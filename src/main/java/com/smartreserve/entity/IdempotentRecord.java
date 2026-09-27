package com.smartreserve.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.io.Serial;
import java.time.LocalDateTime;

/**
 * 幂等记录实体（对应表 t_idempotent_record）
 *
 * <p><b>职责</b>：持久化「某次业务请求已经执行过」的标记与执行结果，
 * 保证重复请求返回首次结果，而不是重复执行。</p>
 *
 * <p><b>核心设计决策：Redis 幂等 + DB 幂等的双保险</b></p>
 * <table border="1">
 *   <tr><th>层</th><th>手段</th><th>作用</th><th>局限</th></tr>
 *   <tr><td>第一层</td><td>Redis {@code SETNX idem:{userId}:{requestId}} EX 1800</td>
 *       <td>挡住 99% 的重复请求，<b>不落库、无 IO 开销</b>，性能最好</td>
 *       <td>⚠️ Redis 主从切换时可能丢失写入（异步复制），
 *           极端情况下幂等失效</td></tr>
 *   <tr><td>第二层</td><td>DB 唯一索引 {@code uk_biz_type_key}</td>
 *       <td>物理层面的保证，Redis 挂了也不会重复下单</td>
 *       <td>需要一次数据库往返（仅在 Redis 判定「非重复」时才走到）</td></tr>
 * </table>
 * <p><b>为什么两层都要</b>：只用 Redis，丢数据就重复下单；
 * 只用 DB，每次请求都要写库，性能不可接受。
 * <b>快路径 + 慢路径的组合是幂等设计的标准范式。</b></p>
 *
 * <p><b>为什么保存 {@code resultJson}（首次执行结果）</b></p>
 * <ul>
 *   <li>重复请求不应该返回「请勿重复提交」这种错误 ——
 *       用户的真实意图是「我要预约」，而预约已经成功了。</li>
 *   <li>返回首次结果（订单号）才是正确的用户体验：
 *       用户连点两次，两次都看到同一个订单号，心里是踏实的。</li>
 *   <li>⚠️ 代价是存储空间。所以要设置 {@code expireTime} 并定期清理
 *       （本项目保留 30 分钟，覆盖用户的整个重试窗口）。</li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>幂等键必须由客户端生成</b>：若由服务端生成，每次请求都会得到新 key，
 *       幂等机制完全失效。客户端（前端/调用方）在<b>发起请求前</b>生成 UUID 并复用，
 *       才能保证「同一次业务意图」对应同一个 key。</li>
 *   <li><b>{@code bizType} 的作用</b>：区分不同业务的幂等命名空间。
 *       同一个 requestId 可能被用于「下单」和「支付」两个动作，
 *       若不加 bizType 会互相冲突。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("t_idempotent_record")
@Schema(description = "幂等记录")
public class IdempotentRecord extends BaseEntity {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 业务类型（幂等命名空间）。
     * <p>如 {@code RESERVATION_SUBMIT} / {@code PAYMENT_CREATE}。</p>
     */
    @Schema(description = "业务类型", example = "RESERVATION_SUBMIT")
    private String bizType;

    /**
     * 幂等键（通常为 {@code userId + ":" + requestId}）。
     */
    @Schema(description = "幂等键")
    private String bizKey;

    /**
     * 首次执行的返回结果（JSON）。
     * <p>重复请求直接返回该结果，保证「连点两次看到同一个订单号」。</p>
     */
    @Schema(description = "首次执行的返回结果（JSON）")
    private String resultJson;

    /**
     * 过期时间（用于定期清理，避免表无限膨胀）。
     */
    @Schema(description = "过期时间")
    private LocalDateTime expireTime;
}
