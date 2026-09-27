package com.smartreserve.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.io.Serial;

/**
 * 票种实体（对应表 t_ticket_type）
 *
 * <p><b>职责</b>：承载「场次下可预约的票种」，是<b>库存预扣与扣减的真实维度</b>。</p>
 *
 * <p><b>设计决策一：为什么库存维度是「票种级」而不是「场次级」</b></p>
 * <ul>
 *   <li>限购、价格、退款规则都挂在票种上。若只在场次级预扣，
 *       无法表达「成人票卖完了但儿童票还有」这种真实场景。</li>
 *   <li>场次级的 {@code total_stock} 只是「各票种库存之和」的展示视图，
 *       预扣/扣减/回补全部发生在票种级。</li>
 * </ul>
 *
 * <p><b>设计决策二：库存字段为什么拆成三个</b></p>
 * <table border="1">
 *   <tr><th>字段</th><th>含义</th><th>作用</th></tr>
 *   <tr><td>{@code totalStock}</td><td>总库存</td><td>分母</td></tr>
 *   <tr><td>{@code soldStock}</td><td>已售库存</td>
 *       <td>最终一致地反映「真正卖出去的数量」</td></tr>
 *   <tr><td>{@code lockedStock}</td><td>预扣中库存</td>
 *       <td>⚠️ <b>对账的关键</b>：Redis 已预扣但 DB 尚未确认出票的数量。
 *           它让「Redis 与 DB 的差异」可被观测 ——
 *           若 lockedStock 长期不归零，说明有出票任务失败堆积</td></tr>
 * </table>
 * <p><b>可用库存 = totalStock - soldStock - lockedStock</b>，
 * 这个表达式直接写进 UPDATE 的 WHERE 条件，实现「悲观校验 + 原子更新」。</p>
 *
 * <p><b>设计决策三：为什么用 {@code priceCent}（分）而不是 decimal</b></p>
 * <ul>
 *   <li>浮点数（float/double）无法精确表示 0.1 这类十进制小数，
 *       {@code 0.1 + 0.2 != 0.3} 是经典问题，在资金场景不可接受。</li>
 *   <li>{@code decimal(10,2)} 可以精确，但在 Java 侧要用 {@code BigDecimal}，
 *       运算有额外开销，且容易忘记指定 scale 导致精度问题。</li>
 *   <li><b>用 int 存「分」</b>：整数运算绝对精确、性能最好、跨语言一致
 *       （支付宝/微信的接口也用分作为单位）。展示时前端除以 100 即可。</li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>库存扣减 SQL 的正确写法</b>（本项目核心）：
 *       <pre>{@code
 * UPDATE t_ticket_type
 * SET sold_stock = sold_stock + #{qty}, version = version + 1
 * WHERE id = #{id} AND total_stock - sold_stock - locked_stock >= #{qty}
 * }</pre>
 *       ⚠️ <b>绝不能「先 SELECT 查库存，再 UPDATE 扣减」</b> ——
 *       两个线程可能都读到「剩余 1」，双双通过校验，导致超卖。
 *       把校验条件写进 UPDATE 的 WHERE，由 InnoDB 行锁保证原子性。</li>
 *   <li>{@code ticketKind} 与 {@code specJson} 的分工：见 {@code TicketKind} 类注释。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("t_ticket_type")
@Schema(description = "票种")
public class TicketType extends BaseEntity {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 所属场次 ID。
     */
    @Schema(description = "所属场次ID")
    private Long sessionId;

    /**
     * 票种名称。
     */
    @Schema(description = "票种名称", example = "成人票")
    private String name;

    /**
     * 票种编码（便于与外部系统对接）。
     */
    @Schema(description = "票种编码", example = "ADULT")
    private String code;

    /**
     * 单价（单位：<b>分</b>）。
     * <p>⚠️ 用整数存分，避免浮点精度问题。</p>
     */
    @Schema(description = "单价（分）", example = "5000")
    private Integer priceCent;

    /**
     * 总库存。
     */
    @Schema(description = "总库存", example = "200")
    private Integer totalStock;

    /**
     * 已售库存（DB 侧最终一致）。
     */
    @Schema(description = "已售库存")
    private Integer soldStock;

    /**
     * 预扣中库存。
     * <p>用于对账：Redis 已预扣但 DB 尚未确认的数量。</p>
     */
    @Schema(description = "预扣中库存（对账用）")
    private Integer lockedStock;

    /**
     * 每人限购数（覆盖场次级默认值）。
     */
    @Schema(description = "每人限购数", example = "2")
    private Integer perUserLimit;

    /**
     * 票种类型。
     * <p>1 免费票 / 2 普通付费票 / 3 可退票 / 4 会员专享票 / 5 凭证兑换票。</p>
     */
    @Schema(description = "票种类型：1免费 2付费 3可退 4会员专享 5凭证兑换", example = "3")
    private Integer ticketKind;

    /**
     * 票种差异化规则（JSON）。
     * <p>示例：{@code {"kind":"REFUNDABLE","priceCent":5000,"refundDeadlineHours":24}}</p>
     * <p>反序列化时通过 Jackson 的 {@code @JsonTypeInfo} 还原成具体的 {@code TicketSpec} 实现。</p>
     */
    @Schema(description = "票种差异化规则（JSON）")
    private String specJson;

    /**
     * 上架状态。1 上架 / 0 下架。
     */
    @Schema(description = "上架状态：1上架 0下架", example = "1")
    private Integer status;

    // ==================================================================================
    //  领域方法（充血模型：把「与自身状态相关的判断」放在实体里）
    // ==================================================================================

    /**
     * 计算可用库存。
     *
     * <p><b>为什么把该方法放在实体上（充血模型）而不是 Service</b>：
     * 「可用库存」的定义是这个实体自身的属性，把它放在实体上，
     * 任何使用方（扣减、展示、对账、运营后台）都会得到<b>完全一致</b>的计算结果，
     * 不会出现「某处忘了减 lockedStock」的 bug。</p>
     *
     * @return 可用库存（不小于 0）
     */
    public int availableStock() {
        int total = totalStock == null ? 0 : totalStock;
        int sold = soldStock == null ? 0 : soldStock;
        int locked = lockedStock == null ? 0 : lockedStock;
        return Math.max(0, total - sold - locked);
    }

    /**
     * 判断是否已售罄。
     *
     * @return true 表示售罄
     */
    public boolean isSoldOut() {
        return availableStock() <= 0;
    }
}
