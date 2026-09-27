package com.smartreserve.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.io.Serial;
import java.time.LocalDateTime;

/**
 * 候补记录实体（对应表 t_waitlist）
 *
 * <p><b>职责</b>：记录用户在售罄场次中的候补排队信息，支撑「有人取消则自动递补」。</p>
 *
 * <p><b>核心设计决策一：为什么 DB 表 + Redis ZSet 要双写</b></p>
 * <table border="1">
 *   <tr><th>存储</th><th>承担职责</th><th>不可替代的理由</th></tr>
 *   <tr><td>Redis ZSet</td><td><b>性能</b>：递补时取队首</td>
 *       <td>{@code ZPOPMIN} 是 O(logN) 且原子。
 *           相比「查 DB ORDER BY create_time LIMIT 1」，快几个数量级，
 *           且不会出现「两个线程取到同一用户」的并发问题</td></tr>
 *   <tr><td>MySQL 表</td><td><b>可靠性</b>：持久化与审计</td>
 *       <td>Redis 可能因主从切换、内存淘汰、误操作丢数据。
 *           候补记录承载着「用户的期待」，丢失会引发投诉，必须持久化</td></tr>
 * </table>
 * <p><b>双写策略</b>：先写 DB（成功后再写 Redis）；
 * 若 Redis 写失败，由对账任务从 DB 重建 ZSet。
 * <b>顺序不能反</b> —— 先写 Redis 再写 DB，若 DB 失败，
 * Redis 里会留下「幽灵候补用户」，被递补时生成不了订单。</p>
 *
 * <p><b>核心设计决策二：为什么需要 {@code seq} 字段（除了 createTime）</b></p>
 * <ul>
 *   <li>{@code createTime} 是 {@code DATETIME}，精度只到<b>秒</b>。
 *       放票瞬间可能有上千人同时候补，同一秒内无法区分先后。</li>
 *   <li>{@code seq} 用<b>毫秒时间戳</b>，精度足够；且它同时作为 Redis ZSet 的 score，
 *       保证「DB 排序结果」与「Redis 出队顺序」<b>完全一致</b>。</li>
 *   <li>⚠️ 若两者不一致，会出现「DB 里排第 3 的人先被递补」这种不可解释的现象。</li>
 * </ul>
 *
 * <p><b>核心设计决策三：递补必须有超时（{@code expireTime}）</b></p>
 * <ul>
 *   <li>被递补的用户若一直不支付，名额会被永久占用 —— 这违背了候补机制的初衷。</li>
 *   <li>所以递补时设置 5 分钟支付时限，超时则标记为「已过期」并<b>顺延给下一位</b>。</li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>公平性的技术保证</b>：候补的公平性不能靠「大概按时间」，
 *       必须有精确、单调递增的排序依据。毫秒时间戳在同秒高并发下仍可能重复，
 *       更严格的做法是用<b>全局自增序列</b>（Redis {@code INCR} 或 DB 自增列）。</li>
 *   <li><b>幂等</b>：{@code uk_session_tt_user} 唯一索引防止同一用户重复候补；
 *       递补动作加分布式锁（{@code lock:waitlist:{sid}:{ttid}}）防止并发回补时重复递补。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("t_waitlist")
@Schema(description = "候补记录")
public class Waitlist extends BaseEntity {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 场次 ID。
     */
    @Schema(description = "场次ID")
    private Long sessionId;

    /**
     * 票种 ID。
     */
    @Schema(description = "票种ID")
    private Long ticketTypeId;

    /**
     * 用户 ID。
     */
    @Schema(description = "用户ID")
    private Long userId;

    /**
     * 排队序号（毫秒时间戳，同时作为 Redis ZSet 的 score）。
     * <p>⚠️ 保证「DB 排序结果」与「Redis 出队顺序」完全一致。</p>
     */
    @Schema(description = "排队序号（毫秒时间戳）", example = "1758014400123")
    private Long seq;

    /**
     * 候补状态。
     * <p>1 排队中 / 2 已递补待支付 / 3 已成功 / 4 已过期 / 5 已放弃。</p>
     */
    @Schema(description = "候补状态：1排队中 2已递补待支付 3已成功 4已过期 5已放弃", example = "1")
    private Integer status;

    /**
     * 被递补时的通知时间。
     */
    @Schema(description = "递补通知时间")
    private LocalDateTime notifyTime;

    /**
     * 递补后的支付截止时间。
     * <p>超时则顺延给下一位候补用户。</p>
     */
    @Schema(description = "递补后支付截止时间")
    private LocalDateTime expireTime;

    /**
     * 候补成功时生成的订单号。
     */
    @Schema(description = "候补成功生成的订单号")
    private String orderNo;

    /**
     * 判断候补记录是否仍在有效队列中。
     *
     * @return true 表示仍活跃
     */
    public boolean isActive() {
        return status != null && (status == 1 || status == 2);
    }

    /**
     * 判断递补后是否已超过支付时限。
     *
     * @return true 表示已超时
     */
    public boolean isPromotionExpired() {
        return status != null && status == 2
                && expireTime != null
                && LocalDateTime.now().isAfter(expireTime);
    }
}
