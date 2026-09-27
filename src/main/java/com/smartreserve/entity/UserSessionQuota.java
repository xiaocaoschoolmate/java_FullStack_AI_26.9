package com.smartreserve.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.io.Serial;

/**
 * 用户-场次限购额度实体（对应表 t_user_session_quota）
 *
 * <p><b>职责</b>：精确记录「某用户在某场次已占用多少预约额度」，
 * 是限购规则的<b>数据库侧权威依据</b>。</p>
 *
 * <p><b>核心设计决策：为什么必须有一张独立的计数表</b></p>
 * <table border="1">
 *   <tr><th>方案</th><th>能否实现</th><th>问题</th></tr>
 *   <tr><td>订单表加唯一索引 {@code (user_id, session_id)}</td><td>❌</td>
 *       <td>只能限制「1 条订单」，无法支持限购 2 张</td></tr>
 *   <tr><td>订单表加 {@code (user_id, session_id, active_flag)} 唯一索引</td><td>❌</td>
 *       <td>仍只能限制「1 条有效订单」；且「取消后额度释放」需要更新 active_flag，
 *           更新时机稍有偏差就会误判</td></tr>
 *   <tr><td>每次下单 {@code SELECT COUNT(*) FROM t_reservation_order WHERE ...}</td>
 *       <td>⚠️ 可行但差</td>
 *       <td>① COUNT 在大表上很慢；② <b>并发下两个请求都读到 0</b>，
 *           双双通过校验 → 限购失效</td></tr>
 *   <tr><td><b>独立计数表 + 条件更新</b></td><td>✅</td>
 *       <td>见下方 SQL。原子、高效、语义精确</td></tr>
 * </table>
 *
 * <p><b>正确的限购校验 SQL</b></p>
 * <pre>{@code
 * UPDATE t_user_session_quota
 * SET used_count = used_count + #{qty}, version = version + 1
 * WHERE user_id = #{userId}
 *   AND session_id = #{sessionId}
 *   AND used_count + #{qty} <= limit_count;
 * -- 影响行数 = 0 → 超出限购，业务拒绝
 * }</pre>
 * <p>把校验条件写进 WHERE，由 InnoDB 行锁保证原子性 ——
 * 这与库存扣减是同一个思路，<b>「悲观校验 + 原子更新」是并发扣减的通用解法</b>。</p>
 *
 * <p><b>为什么 {@code usedCount} 包含未支付的订单</b></p>
 * <ul>
 *   <li>若只统计「已支付」，用户可以在 15 分钟支付窗口内反复下单，
 *       每次都通过校验 → 一个人占满整个场次的名额。</li>
 *   <li>所以 {@code usedCount} 在<b>下单时</b>就 +1，在<b>订单取消/超时</b>时才 -1。</li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>「计数表」模式</b>：把「聚合计算」变成「原子计数」，
 *       是用空间换时间的经典手法。类似的还有「点赞数」「粉丝数」。
 *       ⚠️ 代价是必须保证计数的增减与业务动作严格配对，否则会漂移。
 *       本项目用「定时对账任务」校验 {@code usedCount} 与订单表的实际数量是否一致。</li>
 *   <li><b>Redis 与 DB 的分工</b>：Redis 挡掉 99% 的并发请求（快），
 *       DB 唯一索引 + 条件更新做最终防线（稳）。<b>单用任何一个都有漏洞</b>：
 *       只用 Redis 丢数据就失效，只用 DB 每请求都打库。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("t_user_session_quota")
@Schema(description = "用户-场次限购额度")
public class UserSessionQuota extends BaseEntity {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 用户 ID。
     */
    @Schema(description = "用户ID")
    private Long userId;

    /**
     * 场次 ID。
     */
    @Schema(description = "场次ID")
    private Long sessionId;

    /**
     * 已占用数量（<b>包含未支付订单</b>）。
     */
    @Schema(description = "已占用数量（含未支付）", example = "1")
    private Integer usedCount;

    /**
     * 限购上限（下单时从场次/票种规则快照）。
     * <p><b>为什么快照而不实时读取</b>：若运营中途调整限购数，
     * 已下单用户的历史额度不应被追溯修改，否则会出现
     * 「已占用 2 张，但新上限是 1 张」的矛盾状态。</p>
     */
    @Schema(description = "限购上限（快照）", example = "2")
    private Integer limitCount;

    /**
     * 判断是否还有剩余额度。
     *
     * @param quantity 本次预约数量
     * @return true 表示额度充足
     */
    public boolean hasQuotaFor(int quantity) {
        int used = usedCount == null ? 0 : usedCount;
        int limit = limitCount == null ? 0 : limitCount;
        return used + quantity <= limit;
    }
}
