package com.smartreserve.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.smartreserve.common.enums.CancelReason;
import com.smartreserve.common.enums.OrderStatus;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.io.Serial;
import java.time.LocalDateTime;

/**
 * 预约单实体（对应表 t_reservation_order）—— <b>本项目最核心的实体</b>
 *
 * <p><b>职责</b>：承载一次预约的完整生命周期，是状态机的宿主。</p>
 *
 * <p><b>一、关键字段的设计理由</b></p>
 * <table border="1">
 *   <tr><th>字段</th><th>设计理由</th></tr>
 *   <tr><td>{@code orderNo}</td>
 *       <td>对外业务单号（如 {@code R202609161830001234}）。
 *           客服按此查单；也用于「支付渠道的回调定位」——
 *           渠道回调只会带我方单号，不会带 19 位雪花 ID</td></tr>
 *   <tr><td>{@code sessionStartTime}</td>
 *       <td>⚠️ <b>冗余字段</b>：场次开始时间。
 *           「我的预约」列表需要按场次时间排序展示，
 *           若不冗余，每查一次列表都要 join 场次表。
 *           <b>归属</b>：下单时写入一次，永不更新（场次时间不会变）</td></tr>
 *   <tr><td>{@code ticketTypeName}</td>
 *       <td>⚠️ <b>快照字段</b>：票种名称。
 *           运营改名后，历史订单必须仍显示「下单时的名称」，
 *           否则用户看到的订单与记忆不符，引发客诉</td></tr>
 *   <tr><td>{@code unitPriceCent} / {@code totalAmountCent}</td>
 *       <td>⚠️ <b>快照字段</b>：价格。同理，改价不能影响历史订单。
 *           <b>财务原则：交易凭证上的金额必须在交易发生时固化</b></td></tr>
 *   <tr><td>{@code requestId}</td>
 *       <td>幂等号。配合 {@code uk_request_id} 唯一索引，
 *           是「防重复提交」的最后一道防线（Redis 挂了也不会重复下单）</td></tr>
 *   <tr><td>{@code expireTime}</td>
 *       <td>支付截止时间 = 出票完成时间 + 15 分钟。
 *           超时扫描任务依据 {@code idx_status_expire} 索引快速定位过期订单</td></tr>
 *   <tr><td>{@code cancelReason}</td>
 *       <td>⚠️ <b>取消原因必须区分</b>（用户取消/超时/运营取消/风控）。
 *           不区分就无法做运营分析，也无法划分责任</td></tr>
 *   <tr><td>{@code status}</td>
 *       <td>状态码（tinyint）。⚠️ 用数字码而非枚举字符串，
 *           8 条理由见 {@code OrderStatus} 类注释</td></tr>
 * </table>
 *
 * <p><b>二、为什么需要 {@code t_user_session_quota} 而不是在订单表上加唯一约束</b></p>
 * <ul>
 *   <li>限购规则是「每人每场次最多 2 张」，且<b>取消后额度要释放</b>。</li>
 *   <li>唯一索引只能表达「唯一」或「不唯一」，<b>无法表达「最多 N 条」</b>，
 *       更无法表达「只有有效订单才计数」。</li>
 *   <li>若硬用 {@code (user_id, session_id, active_flag)} 唯一索引，
 *       只能限制「1 条有效订单」，无法支持限购 2 张。</li>
 *   <li><b>结论</b>：用独立的计数表 + 条件更新
 *       （{@code UPDATE ... WHERE used_count + n <= limit_count}）才能精确表达该语义。</li>
 * </ul>
 *
 * <p><b>三、状态机的实现位置（重要架构决策）</b></p>
 * <ul>
 *   <li><b>白名单校验</b>放在 {@code OrderStatus.canTransferTo()} ——
 *       拦住「逻辑上不该发生」的流转（代码 bug、误调用）。</li>
 *   <li><b>并发控制</b>靠 SQL 的 CAS：{@code UPDATE ... WHERE id = ? AND status = ?} ——
 *       拦住「并发下同时发生」的流转（重复回调、定时任务与用户操作撞车）。</li>
 *   <li>⚠️ <b>为什么不用 version 字段做 CAS</b>：
 *       「状态」本身就是最精确的并发控制条件，语义比版本号清晰得多。
 *       {@code WHERE status = 10} 一眼就能看出「只有待支付状态才能被取消」，
 *       而 {@code WHERE version = 3} 则需要回溯上下文才知道意图。</li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>快照 vs 引用</b>：订单类实体应<b>快照</b>关键信息（价格、名称），
 *       而不是只存外键。因为「历史凭证必须忠实反映当时的约定」，
 *       这是财务系统的铁律。</li>
 *   <li><b>冗余字段的归属必须明确</b>：本表冗余了 {@code sessionStartTime}、
 *       {@code ticketTypeName}、{@code unitPriceCent}，全部是
 *       「下单时写入一次、永不更新」的字段，因此不会产生不一致。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("t_reservation_order")
@Schema(description = "预约单")
public class ReservationOrder extends BaseEntity {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 对外订单号。
     */
    @Schema(description = "对外订单号", example = "R202609161830001234")
    private String orderNo;

    /**
     * 下单用户 ID。
     */
    @Schema(description = "下单用户ID")
    private Long userId;

    /**
     * 场次 ID。
     */
    @Schema(description = "场次ID")
    private Long sessionId;

    /**
     * 场次开始时间（冗余快照，用于列表排序展示）。
     */
    @Schema(description = "场次开始时间（冗余）")
    private LocalDateTime sessionStartTime;

    /**
     * 票种 ID。
     */
    @Schema(description = "票种ID")
    private Long ticketTypeId;

    /**
     * 票种名称（快照，票种改名不影响历史订单）。
     */
    @Schema(description = "票种名称（下单时快照）")
    private String ticketTypeName;

    /**
     * 预约数量。
     */
    @Schema(description = "预约数量", example = "1")
    private Integer quantity;

    /**
     * 下单时单价（分，快照）。
     */
    @Schema(description = "下单时单价（分，快照）", example = "5000")
    private Integer unitPriceCent;

    /**
     * 应付总额（分，快照）。
     */
    @Schema(description = "应付总额（分，快照）", example = "5000")
    private Integer totalAmountCent;

    /**
     * 订单状态码。
     * <p>0 已受理 / 10 待支付 / 20 支付中 / 30 已支付 / 40 已核销 /
     * 50 已取消 / 60 超时关闭 / 70 退款中 / 80 已退款 / 90 异常。</p>
     */
    @Schema(description = "订单状态码：0已受理 10待支付 20支付中 30已支付 40已核销 50已取消 60超时关闭 70退款中 80已退款 90异常",
            example = "10")
    private Integer status;

    /**
     * 幂等号（前端生成的 UUID）。
     * <p>配合 {@code uk_request_id} 唯一索引，是防重复提交的最后一道防线。</p>
     */
    @Schema(description = "幂等号（客户端生成）")
    private String requestId;

    /**
     * 支付截止时间。
     */
    @Schema(description = "支付截止时间")
    private LocalDateTime expireTime;

    /**
     * 支付成功时间。
     */
    @Schema(description = "支付成功时间")
    private LocalDateTime payTime;

    /**
     * 取消时间。
     */
    @Schema(description = "取消时间")
    private LocalDateTime cancelTime;

    /**
     * 取消原因码。
     * <p>1 用户取消 / 2 超时 / 3 运营取消 / 4 支付失败 / 5 风控拦截 / 6 系统异常。</p>
     */
    @Schema(description = "取消原因：1用户取消 2超时 3运营取消 4支付失败 5风控拦截 6系统异常")
    private Integer cancelReason;

    /**
     * 来源渠道。1 小程序 / 2 App / 3 H5 / 4 运营代下单。
     */
    @Schema(description = "来源渠道：1小程序 2App 3H5 4运营代下单", example = "1")
    private Integer source;

    /**
     * 备注。
     */
    @Schema(description = "备注")
    private String remark;

    // ==================================================================================
    //  领域方法（充血模型）
    // ==================================================================================

    /**
     * 获取状态枚举。
     *
     * <p><b>为什么提供这个方法</b>：业务代码里到处写
     * {@code OrderStatus.of(order.getStatus())} 很啰嗦，
     * 而且容易忘记转换直接比较数字。提供该方法后，
     * 调用点变成 {@code order.status().isFinal()}，既短又不会出错。</p>
     *
     * @return 状态枚举
     */
    public OrderStatus status() {
        return OrderStatus.of(this.status);
    }

    /**
     * 获取取消原因枚举。
     *
     * @return 取消原因枚举，未取消时返回 null
     */
    public CancelReason cancelReason() {
        return this.cancelReason == null ? null : CancelReason.ofNullable(this.cancelReason);
    }

    /**
     * 判断订单是否已过支付截止时间。
     *
     * <p>⚠️ 用<b>服务端时间</b>比较，不用前端传来的时间。</p>
     *
     * @return true 表示已过期
     */
    public boolean isExpired() {
        return expireTime != null && LocalDateTime.now().isAfter(expireTime);
    }

    /**
     * 判断订单是否可被用户取消。
     *
     * <p>只有「待支付」状态才允许用户主动取消。已支付的订单需要走退款流程。</p>
     *
     * @return true 表示可取消
     */
    public boolean cancellable() {
        return status() == OrderStatus.PENDING_PAY && !isExpired();
    }

    /**
     * 计算应付金额（分）。
     *
     * @return 应付总额
     */
    public int payableAmountCent() {
        return totalAmountCent == null ? 0 : totalAmountCent;
    }

    /**
     * 是否为免费订单（金额为 0）。
     * <p>免费订单不需要走支付流程，出票后直接进入「已支付」状态。</p>
     *
     * @return true 表示免费
     */
    public boolean isFree() {
        return payableAmountCent() == 0;
    }
}
