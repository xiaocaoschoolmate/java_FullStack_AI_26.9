package com.smartreserve.dto.session;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.io.Serial;
import java.io.Serializable;
import java.time.LocalDateTime;

/**
 * 更新场次请求 DTO（运营端）
 *
 * <p><b>【在业务链路中的位置和作用】</b>：
 * 运营后台「编辑场次」的入参，只允许修改「非关键信息」。</p>
 *
 * <p><b>【涉及的技术原理】</b></p>
 * <ol>
 *   <li><b>⚠️ 为什么更新 DTO 必须独立于创建 DTO</b>：
 *       <pre>
 *   ❌ 复用 SessionCreateDTO 并加一个 id 字段：
 *      · 创建时 id 必须为空、更新时 id 必须非空 —— 两种互斥的校验规则
 *        塞在同一个 DTO 里，只能靠 @Validated 分组（复杂且易错）
 *      · 字段会逐渐分化（如「创建时可设库存，更新时不可」）
 *      · 接口文档上会显示一个「创建时用不到」的 id 字段，误导调用方

 *   ✅ 独立 DTO（本项目）：
 *      · 各自的校验规则独立、清晰
 *      · 未来字段分化时互不影响
 *      · 代价是多一个类 —— 但这是「可维护性」换「一个文件」的划算交易
 *       </pre></li>
 *
 *   <li><b>⚠️ 为什么「库存」和「状态」不在可更新字段里</b>：
 *       <table border="1">
 *         <tr><th>字段</th><th>能否直接改</th><th>原因</th></tr>
 *         <tr><td>{@code totalStock}（库存）</td><td>❌</td>
 *             <td>放票后库存由 Redis 管理，改 DB 不会同步到 Redis，
 *                 会造成「DB 显示有 100 张但 Redis 只有 10 张」的错乱。
 *                 <b>改库存必须走专门的「库存调整」接口</b>（同时改 DB + Redis）</td></tr>
 *         <tr><td>{@code status}（状态）</td><td>❌</td>
 *             <td>状态流转必须走状态机（发布/下架各有专门接口），
 *                 直接改 status 会绕过所有业务校验
 *                 （如「已产生订单的场次不能回退到草稿」）</td></tr>
 *       </table>
 *       <b>原则：DTO 的字段列表本身就是一种「权限控制」</b> ——
 *       不允许改的字段干脆不放进 DTO，比「放进来了再在 Service 里判断」更安全。</li>
 * </ol>
 *
 * <p><b>【业务边界处理】</b></p>
 * <table border="1">
 *   <tr><th>边界场景</th><th>处理方式</th></tr>
 *   <tr><td>并发编辑同一场次</td>
 *       <td>实体有 {@code @Version} 乐观锁，后提交的会因版本不匹配而失败，
 *           提示「场次已被他人修改，请刷新后重试」——
 *           <b>避免「后提交的覆盖先提交的」</b></td></tr>
 *   <tr><td>改时间导致「放票时间晚于场次开始」</td>
 *       <td>Service 层做跨字段校验（JSR-380 单字段注解无法表达）</td></tr>
 *   <tr><td>场次已放票后改标题</td>
 *       <td>✅ 允许。标题是展示信息，不影响已生成的订单
 *           （订单表有 {@code ticketTypeName} 等快照字段）</td></tr>
 *   <tr><td>场次已结束</td>
 *       <td>❌ 拒绝修改（终态不可变）</td></tr>
 * </table>
 *
 * <p><b>【并发扩大 10 倍会先出什么问题】</b></p>
 * <ol>
 *   <li><b>最先出问题：乐观锁冲突率上升</b>。
 *       运营操作是低频的，但若多个运营同时编辑同一批场次
 *       （如批量调整价格），冲突会变多。
 *       <b>应对</b>：① 前端加「编辑锁」（进入编辑页时提示他人正在编辑）；
 *       ② 或改成「字段级更新」——只更新用户实际改动的字段，
 *       而不是全字段覆盖（减少冲突面）。</li>
 *   <li><b>其次是「批量编辑」带来的写入压力</b>。
 *       若支持批量改 1000 个场次，会一次性产生 1000 次 UPDATE。
 *       <b>应对</b>：异步化 + 分批执行，并给运营展示进度。</li>
 *   <li><b>再次是审计日志的膨胀</b>。
 *       每次编辑都写一条审计日志，批量编辑会瞬间产生大量记录。
 *       <b>应对</b>：批量操作合并为一条审计记录
 *       （记录「批量修改了 N 个场次」+ 变更摘要）。</li>
 * </ol>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@Schema(description = "更新场次请求（运营端）")
public class SessionUpdateDTO implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 场次 ID（必填）。
     */
    @NotNull(message = "场次ID不能为空")
    @Schema(description = "场次ID", requiredMode = Schema.RequiredMode.REQUIRED)
    private Long id;

    /**
     * 场次标题。
     */
    @Size(max = 128, message = "场次标题长度不能超过 128")
    @Schema(description = "场次标题")
    private String title;

    /**
     * 封面图地址。
     */
    @Size(max = 255, message = "封面图地址长度不能超过 255")
    @Schema(description = "封面图地址")
    private String coverUrl;

    /**
     * 场馆名称。
     */
    @Size(max = 128, message = "场馆名称长度不能超过 128")
    @Schema(description = "场馆名称")
    private String venueName;

    /**
     * 详细地址。
     */
    @Size(max = 255, message = "地址长度不能超过 255")
    @Schema(description = "详细地址")
    private String address;

    /**
     * 场次开始时间。
     */
    @Schema(description = "场次开始时间（yyyy-MM-dd HH:mm:ss）")
    private LocalDateTime startTime;

    /**
     * 场次结束时间。
     */
    @Schema(description = "场次结束时间（yyyy-MM-dd HH:mm:ss）")
    private LocalDateTime endTime;

    /**
     * 放票时间。
     */
    @Schema(description = "放票开始时间（yyyy-MM-dd HH:mm:ss）")
    private LocalDateTime saleStartTime;

    /**
     * 停售时间。
     */
    @Schema(description = "停售时间（yyyy-MM-dd HH:mm:ss）")
    private LocalDateTime saleEndTime;

    /**
     * 每人限购数。
     */
    @Min(value = 1, message = "限购数不能小于 1")
    @Max(value = 10, message = "限购数不能超过 10")
    @Schema(description = "每人限购数")
    private Integer perUserLimit;

    /**
     * 预约规则快照（JSON）。
     */
    @Schema(description = "预约规则（JSON）")
    private String ruleJson;

    /**
     * 乐观锁版本号。
     *
     * <p>⚠️ <b>这是防「丢失更新」的关键</b>：前端在打开编辑页时拿到 version，
     * 提交时原样带回。若期间有他人修改过，version 已变化，
     * UPDATE 会因 {@code WHERE version = ?} 不匹配而影响行数为 0，
     * Service 据此提示用户「场次已被他人修改」。</p>
     *
     * <p>⚠️ 不传 version 时，乐观锁退化为「无锁更新」，
     * 后提交的会静默覆盖先提交的修改 —— 这就是「丢失更新」问题。</p>
     */
    @Schema(description = "乐观锁版本号（从详情接口获取，原样回传）")
    private Integer version;
}
