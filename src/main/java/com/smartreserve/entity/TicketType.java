package com.smartreserve.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.io.Serial;

/**
 * 票种实体（对应表 t_ticket_type）  承载「场次下可预约的票种」，是库存预扣与扣减的真实维度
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
     * <p>⚠️ 本项目实际采用<b>单阶段</b>库存流程（抢票只做 Redis 预扣，出票时直接扣
     * {@code sold_stock}），未启用「预扣 → 出票」两阶段，因此该字段<b>恒为 0</b>，仅作预留。
     * 详见 {@code TicketTypeMapper.deductStock} 的现状说明。</p>
     */
    @Schema(description = "预扣中库存（当前未启用，恒为 0）")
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
