package com.smartreserve.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.io.Serial;
import java.time.LocalDateTime;

/**
 * 场次实体（对应表 t_session）
 *
 * <p><b>职责</b>：承载「可预约的场次」信息，是整个预约业务的顶层实体。</p>
 *
 * <p><b>⚠️ 命名说明：为什么叫 SessionInfo 而不是 Session</b></p>
 * <ul>
 *   <li>Web 项目中 {@code Session} 通常指 {@code jakarta.servlet.http.HttpSession}，
 *       同名会让读代码的人产生歧义（尤其在本项目还用 JWT 无状态鉴权的语境下）。</li>
 *   <li>{@code SessionInfo} 表意明确：「场次信息」，且与表名 {@code t_session} 保持可推导关系。</li>
 *   <li><b>命名原则</b>：类名要能让人<b>一眼看出它的业务含义</b>，
 *       避免与框架/语言中的通用概念撞名。这是《阿里巴巴Java开发手册》中
 *       「命名要体现业务语义」的具体落地。</li>
 * </ul>
 *
 * <p><b>一、关键字段的设计理由</b></p>
 * <table border="1">
 *   <tr><th>字段</th><th>设计理由</th></tr>
 *   <tr><td>{@code sessionNo}</td>
 *       <td>对外业务编号（如 {@code S20260916A001}）。
 *           客服按编号查场次比按 19 位雪花 ID 方便得多；
 *           同时编号带日期前缀，便于人工识别</td></tr>
 *   <tr><td>{@code saleStartTime}</td>
 *       <td><b>放票时间</b>，整个预约链路的时间基准。
 *           ⚠️ 校验「是否到放票时间」必须用服务端时间，
 *           前端倒计时仅作展示（前端时间可被篡改）</td></tr>
 *   <tr><td>{@code totalStock}</td>
 *       <td>⚠️ <b>冗余字段</b>：真实库存维度在 {@code t_ticket_type}。
 *           这里的汇总值仅用于列表页展示。
 *           若不冗余，列表页 100 行就要做 100 次 SUM 聚合</td></tr>
 *   <tr><td>{@code perUserLimit}</td>
 *       <td>场次级限购默认值，可被票种级配置覆盖。
 *           两级配置的设计让运营可以「整场设 2 张，VIP 票单独设 1 张」</td></tr>
 *   <tr><td>{@code ruleJson}</td>
 *       <td>规则快照（是否实名、需提前到场分钟数、退款截止小时数）。
 *           用 JSON 而非拆成多个列，是因为这些规则<b>会持续增加</b>，
 *           每加一条规则就加一列会导致表结构频繁变更</td></tr>
 *   <tr><td>{@code version}</td>
 *       <td>乐观锁。防止两个运营同时编辑同一场次时「后提交的覆盖先提交的」</td></tr>
 * </table>
 *
 * <p><b>二、为什么 {@code totalStock} 冗余却不会不一致</b></p>
 * <ul>
 *   <li>它是<b>读多写少</b>的展示字段，只在「场次发布」时写入一次，
 *       后续库存变化不更新它（保持「总库存」语义，而非「剩余库存」）。</li>
 *   <li>剩余库存 = {@code totalStock - soldStock}，由票种实时计算或从 Redis 读取。</li>
 *   <li><b>设计原则</b>：冗余字段必须明确「谁负责更新、何时更新」，
 *       否则就会变成「谁都不敢改、谁都不改」的脏数据。</li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>JSON 列 vs 多列</b>：MySQL 5.7+ 支持原生 JSON 类型，
 *       可索引（需建虚拟列 + 索引）。适合「字段会频繁增加」的场景。
 *       ⚠️ 缺点是「无法用普通索引高效过滤」，所以<b>需要查询的字段必须独立成列</b>。</li>
 *   <li><b>冗余字段的取舍</b>：用空间换查询性能。
 *       ⚠️ 代价是「更新时可能漏改」，所以冗余字段越少越好，且必须有明确归属。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("t_session")
@Schema(description = "预约场次")
public class SessionInfo extends BaseEntity {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 场次编号（对外展示，业务唯一）。
     */
    @Schema(description = "场次编号（对外展示）", example = "S20260916A001")
    private String sessionNo;

    /**
     * 场次标题。
     */
    @Schema(description = "场次标题", example = "9月20日上午 体检中心 A区")
    private String title;

    /**
     * 封面图地址。
     */
    @Schema(description = "封面图地址")
    private String coverUrl;

    /**
     * 类目。
     * <p>1 体检 / 2 疫苗 / 3 景区 / 4 考场 / 5 政务 / 6 餐饮。</p>
     * <p>用类目而非「写死业务类型」，是为了让同一套代码支持多种预约业务。</p>
     */
    @Schema(description = "类目：1体检 2疫苗 3景区 4考场 5政务 6餐饮", example = "1")
    private Integer category;

    /**
     * 场馆名称。
     */
    @Schema(description = "场馆名称")
    private String venueName;

    /**
     * 详细地址。
     */
    @Schema(description = "详细地址")
    private String address;

    /**
     * 场次开始时间。
     * <p>决定：退款截止时间、核销窗口起始时间。</p>
     */
    @Schema(description = "场次开始时间")
    private LocalDateTime startTime;

    /**
     * 场次结束时间。
     */
    @Schema(description = "场次结束时间")
    private LocalDateTime endTime;

    /**
     * <b>放票时间</b> —— 预约链路的时间基准。
     * <p>定时任务扫描 {@code status=20 且 sale_start_time <= now} 的场次并置为放票中。</p>
     */
    @Schema(description = "放票开始时间")
    private LocalDateTime saleStartTime;

    /**
     * 停售时间。
     */
    @Schema(description = "停售时间")
    private LocalDateTime saleEndTime;

    /**
     * 总库存（冗余汇总值，仅用于列表展示）。
     * <p>⚠️ 真实库存维度在 {@code t_ticket_type}。</p>
     */
    @Schema(description = "总库存（汇总值，展示用）", example = "500")
    private Integer totalStock;

    /**
     * 每人限购数（场次级默认值，可被票种级覆盖）。
     */
    @Schema(description = "每人限购数", example = "2")
    private Integer perUserLimit;

    /**
     * 场次状态。
     * <p>0 草稿 / 10 待发布 / 20 已发布 / 30 放票中 / 40 已售罄 / 50 已结束 / 60 已下架。</p>
     */
    @Schema(description = "场次状态：0草稿 10待发布 20已发布 30放票中 40已售罄 50已结束 60已下架", example = "30")
    private Integer status;

    /**
     * 预约规则快照（JSON）。
     * <p>示例：{@code {"needRealName":true,"arriveAheadMinutes":30,"refundDeadlineHours":24}}</p>
     */
    @Schema(description = "预约规则快照（JSON）")
    private String ruleJson;

    /**
     * 创建人（运营账号 ID）。
     */
    @Schema(description = "创建人运营账号ID")
    private Long createBy;
}
