package com.smartreserve.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.io.Serial;

/**
 * 库存流水实体（对应表 t_stock_flow）—— 库存可审计的唯一依据
 *
 * <p><b>职责</b>：记录每一次库存变更的完整链路（谁触发、变更多少、变更前后是多少），
 * 让库存从「一个数字」变成「一本可核对的账」。</p>
 *
 * <p><b>核心设计决策：为什么必须记库存流水</b></p>
 * <p>面试官问「你怎么证明没有超卖」，只有两种回答：</p>
 * <table border="1">
 *   <tr><th>回答</th><th>说服力</th></tr>
 *   <tr><td>「我用了 Redis Lua，是原子的，所以不会超卖」</td>
 *       <td>⚠️ 只是<b>论证</b>，没有<b>证据</b>。一旦出现不一致，无法定位是哪个环节出的问题</td></tr>
 *   <tr><td>「我有库存流水表，可以用 SQL 断言验证」<br>
 *       <code>SELECT SUM(change_num) FROM t_stock_flow WHERE change_type=3 ... &lt;= total_stock</code></td>
 *       <td>✅ 这是<b>可执行的证据</b>。而且出问题时能精确定位到「哪一笔变更导致库存异常」</td></tr>
 * </table>
 *
 * <p><b>流水的三种用途</b></p>
 * <ol>
 *   <li><b>对账</b>：定时任务校验「DB 库存 + Redis 库存 + 流水累计」三者是否自洽。</li>
 *   <li><b>排查</b>：出现「幽灵库存」时，逐笔回溯流水，找到多回补或漏扣的那一笔。</li>
 *   <li><b>审计</b>：运营质疑「为什么这个场次只卖了 100 张却显示售罄」时，有据可查。</li>
 * </ol>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>「流水 + 快照」的组合</b>：这是账务系统的标准模式。
 *       快照（{@code total_stock} / {@code sold_stock}）用于快速查询，
 *       流水（本表）用于核对与追溯。
 *       ⚠️ 只有快照没有流水，出了问题就是「一笔糊涂账」。</li>
 *   <li><b>{@code beforeStock} / {@code afterStock}</b>：冗余记录变更前后值，
 *       让回溯时不必依赖「累加计算」（累加一旦有一笔错误，后面全错）。</li>
 *   <li>⚠️ <b>写流水不能失败</b>：库存变更与写流水应在同一个事务里，
 *       否则会出现「库存变了但没记录」的审计盲区。</li>
 * </ul>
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
