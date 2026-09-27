package com.smartreserve.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.io.Serial;
import java.time.LocalDateTime;

/**
 * 支付流水实体（对应表 t_payment_record）
 *
 * <p><b>职责</b>：记录每一次「支付尝试」的完整过程，是资金侧的对账依据与幂等载体。</p>
 *
 * <p><b>核心设计决策一：为什么支付流水独立于订单表</b></p>
 * <table border="1">
 *   <tr><th>维度</th><th>订单表</th><th>支付流水表</th></tr>
 *   <tr><td>语义</td><td><b>业务状态</b>：这笔预约成不成立</td>
 *       <td><b>资金状态</b>：这笔钱收没收到</td></tr>
 *   <tr><td>数量关系</td><td>1 条订单</td>
 *       <td>可能 N 条流水（失败后重试会新建流水）</td></tr>
 *   <tr><td>生命周期</td><td>跟业务走</td><td>跟资金走（可先收后退）</td></tr>
 * </table>
 * <p>若把支付信息塞进订单表，「多次支付尝试」就只能覆盖式更新，
 * <b>丢失了「尝试了几次、每次为什么失败」的审计信息</b>。</p>
 *
 * <p><b>核心设计决策二：{@code uk_out_trade_no} 是支付回调幂等的物理载体</b></p>
 * <pre>{@code
 * // 回调处理逻辑（极简版）
 * try {
 *     paymentRecordMapper.insert(record);   // 唯一键冲突会抛 DuplicateKeyException
 * } catch (DuplicateKeyException e) {
 *     // 说明这条回调已经处理过了，直接返回 success
 *     return "success";
 * }
 * // 首次处理：更新订单状态、发通知...
 * }</pre>
 * <p><b>为什么这比「先查询再插入」可靠</b>：
 * 支付渠道会重复推送回调（未及时收到 200 响应就会重推，最多可重推 8 次）。
 * 「先查后插」在并发重推下两个线程可能都查到「不存在」→ 双双插入成功 → 重复处理。
 * <b>唯一索引把并发控制下沉到数据库，是物理层面的保证。</b></p>
 *
 * <p><b>核心设计决策三：为什么必须保存 {@code rawNotify}（原始回调报文）</b></p>
 * <ul>
 *   <li>出现资金纠纷时，这是唯一的原始证据。</li>
 *   <li>排查「为什么这笔订单没更新状态」时，能直接看到渠道到底推了什么。</li>
 *   <li>⚠️ 成本是存储空间，所以生产环境应设置归档策略
 *       （如 3 个月后转冷存储），而不是无限保留在热表。</li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>{@code out_trade_no} vs {@code channel_trade_no}</b>：
 *       前者是<b>我方</b>生成的支付单号（用于发起支付时告知渠道），
 *       后者是<b>渠道</b>生成的流水号（回调时带回）。
 *       两者都要存：退款时要传 {@code channel_trade_no} 给渠道。</li>
 *   <li><b>金额校验</b>：回调处理时必须校验「渠道返回的金额 == 订单应付金额」，
 *       否则可能出现「付 1 元拿到 5000 元的票」。
 *       对应错误码 {@code PAYMENT_AMOUNT_MISMATCH}。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("t_payment_record")
@Schema(description = "支付流水")
public class PaymentRecord extends BaseEntity {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 我方支付单号（<b>唯一</b>，幂等载体）。
     */
    @Schema(description = "我方支付单号（唯一）")
    private String outTradeNo;

    /**
     * 关联的预约单号。
     */
    @Schema(description = "关联预约单号")
    private String orderNo;

    /**
     * 支付渠道。1 微信 / 2 支付宝 / 3 模拟支付。
     */
    @Schema(description = "支付渠道：1微信 2支付宝 3模拟支付", example = "3")
    private Integer channel;

    /**
     * 支付金额（分）。
     * <p>⚠️ 必须与订单应付金额一致，回调时要做校验。</p>
     */
    @Schema(description = "支付金额（分）", example = "5000")
    private Integer amountCent;

    /**
     * 支付状态。0 待支付 / 1 成功 / 2 失败 / 3 已退款。
     */
    @Schema(description = "支付状态：0待支付 1成功 2失败 3已退款", example = "1")
    private Integer status;

    /**
     * 渠道流水号（渠道生成，退款时需要）。
     */
    @Schema(description = "渠道流水号")
    private String channelTradeNo;

    /**
     * 回调通知时间。
     */
    @Schema(description = "回调通知时间")
    private LocalDateTime notifyTime;

    /**
     * 原始回调报文（对账与纠纷取证用）。
     */
    @Schema(description = "原始回调报文")
    private String rawNotify;

    /**
     * 失败原因（渠道返回的错误描述）。
     */
    @Schema(description = "失败原因")
    private String failReason;

    /**
     * 判断该笔支付是否已成功。
     *
     * @return true 表示成功
     */
    public boolean isSuccess() {
        return status != null && status == 1;
    }
}
