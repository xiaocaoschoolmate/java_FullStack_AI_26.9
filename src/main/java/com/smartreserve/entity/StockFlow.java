package com.smartreserve.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.io.Serial;

/**
 * 库存流水实体（对应表 t_stock_flow）—— 库存可审计的唯一依据
 *
 * 记录每一次库存变更的完整链路（谁触发、变更多少、变更前后是多少），
 *  * 让库存从「一个数字」变成「一本可核对的账」
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("t_stock_flow")
@Schema(description = "库存流水")
public class StockFlow extends BaseEntity {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 关联业务单号（订单号或请求号）。
     */
    @Schema(description = "关联业务单号")
    private String bizNo;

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
     * 变更类型。
     * <p>1 预扣（Redis 扣减） / 2 释放（Redis 回补） /
     * 3 扣减（DB 扣减） / 4 回补（DB 回补）。</p>
     * <p>⚠️ 预扣/释放作用于 Redis，扣减/回补作用于 DB，二者分开记录，
     * 便于对账时分别校验两条链路。</p>
     */
    @Schema(description = "变更类型：1预扣 2释放 3扣减 4回补", example = "1")
    private Integer changeType;

    /**
     * 变更数量（正数表示增加库存，负数表示减少）。
     */
    @Schema(description = "变更数量（正增负减）", example = "-1")
    private Integer changeNum;

    /**
     * 变更前库存。
     */
    @Schema(description = "变更前库存")
    private Integer beforeStock;

    /**
     * 变更后库存。
     */
    @Schema(description = "变更后库存")
    private Integer afterStock;

    /**
     * 变更说明（便于人工排查）。
     */
    @Schema(description = "变更说明")
    private String remark;

    /**
     * 判断是否为「减少库存」的操作。
     *
     * @return true 表示扣减类
     */
    public boolean isDeduction() {
        return changeType != null && (changeType == 1 || changeType == 3);
    }
}
