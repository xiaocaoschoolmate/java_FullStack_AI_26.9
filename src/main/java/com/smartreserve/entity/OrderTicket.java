package com.smartreserve.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.io.Serial;
import java.time.LocalDateTime;

/**
 * 票券明细实体（对应表 t_order_ticket）—— 出票的最终产物
 *
 * <p><b>职责</b>：记录订单下<b>每一张票</b>的信息，是现场核销的操作对象。</p>
 *
 * <p><b>核心设计决策：为什么订单与票券必须分表（一对多）</b></p>
 * <table border="1">
 *   <tr><th>场景</th><th>合表（订单表存票号）</th><th>分表（本项目）</th></tr>
 *   <tr><td>一个订单 2 张票</td><td>需要 {@code ticket_no_1}、{@code ticket_no_2} 两个字段</td>
 *       <td>自然的两行记录</td></tr>
 *   <tr><td>限购从 2 张改成 3 张</td><td>❌ 需要改表结构加字段</td><td>✅ 无需改动</td></tr>
 *   <tr><td><b>部分核销</b>（2 张票用了 1 张）</td>
 *       <td>❌ <b>无法表达</b>。订单状态只有一个，无法同时表示
 *           「已核销 1 张、未核销 1 张」</td>
 *       <td>✅ 每张票独立状态，天然支持</td></tr>
 *   <tr><td>单张票作废</td><td>❌ 同上，无处安放状态</td><td>✅ 直接改该票状态</td></tr>
 * </table>
 * <p><b>关键结论：核销是「票级」动作，不是「订单级」动作。</b>
 * 订单状态（{@code PAID} / {@code USED}）表达的是「这笔交易的整体状态」，
 * 而票券状态表达的是「每一张票的可用性」。二者维度不同，必须分开建模。</p>
 *
 * <p><b>为什么订单状态只有「全部核销」才转 {@code USED}</b></p>
 * <ul>
 *   <li>订单 30 {@code PAID} → 40 {@code USED} 的触发条件是「该订单下所有票券都已核销」。</li>
 *   <li>若部分核销就转 {@code USED}，会导致「还有票没用，但订单显示已完成」，
 *       用户无法再核销剩下的票。</li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>{@code uk_ticket_no} 唯一索引是出票幂等的载体</b>：
 *       MQ 消费失败重试时，若已经出票成功过，第二次插入会因唯一键冲突失败 ——
 *       <b>这个「失败」正是我们想要的信号</b>，捕获它并忽略即可实现幂等，
 *       比「先查再插」可靠得多。</li>
 *   <li><b>{@code qrCode} 的安全设计</b>：核销二维码不应只包含票号（可被枚举伪造），
 *       应包含「票号 + 时间戳 + HMAC 签名」，服务端验签后才允许核销。
 *       ⚠️ 学习项目可简化为票号 + 随机串，但要知道生产环境的做法。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("t_order_ticket")
@Schema(description = "票券明细")
public class OrderTicket extends BaseEntity {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 所属订单 ID。
     */
    @Schema(description = "所属订单ID")
    private Long orderId;

    /**
     * 所属订单号（冗余，便于核销时直接定位订单）。
     */
    @Schema(description = "所属订单号")
    private String orderNo;

    /**
     * 票号（<b>唯一</b>）。
     * <p>唯一索引 {@code uk_ticket_no} 是出票幂等的物理保证。</p>
     */
    @Schema(description = "票号（唯一）", example = "T20260916183000123401")
    private String ticketNo;

    /**
     * 核销二维码内容（含签名，防止伪造）。
     */
    @Schema(description = "核销二维码内容")
    private String qrCode;

    /**
     * 用户 ID（冗余，用于「我的票券」查询）。
     */
    @Schema(description = "用户ID")
    private Long userId;

    /**
     * 场次 ID（冗余，用于按场次统计核销率）。
     */
    @Schema(description = "场次ID")
    private Long sessionId;

    /**
     * 票种 ID（冗余）。
     */
    @Schema(description = "票种ID")
    private Long ticketTypeId;

    /**
     * 座位号（如有）。
     */
    @Schema(description = "座位号")
    private String seatNo;

    /**
     * 票券状态。1 未核销 / 2 已核销 / 3 已作废。
     */
    @Schema(description = "票券状态：1未核销 2已核销 3已作废", example = "1")
    private Integer status;

    /**
     * 核销时间。
     */
    @Schema(description = "核销时间")
    private LocalDateTime checkInTime;

    /**
     * 核销操作人（运营账号 ID，如现场检票员）。
     */
    @Schema(description = "核销操作人ID")
    private Long checkInBy;

    /**
     * 判断票券是否可核销。
     *
     * @return true 表示可核销
     */
    public boolean checkInable() {
        return status != null && status == 1;
    }
}
