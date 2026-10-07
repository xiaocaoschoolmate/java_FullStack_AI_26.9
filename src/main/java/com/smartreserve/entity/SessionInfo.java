package com.smartreserve.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.io.Serial;
import java.time.Duration;
import java.time.LocalDateTime;

/**
 * 场次实体（对应表 t_session）  承载「可预约的场次」信息，是整个预约业务的顶层实体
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
     * 停售时间未配置时的兜底 TTL：7 天。
     */
    private static final long DEFAULT_SALE_TTL_SECONDS = 7 * 24 * 3600L;

    /**
     * 停售时刻前后的缓冲：1 小时。
     */
    private static final long SALE_TTL_BUFFER_SECONDS = 3600L;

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

    // ==================================================================================
    //  领域方法
    // ==================================================================================

    /**
     * 本场次相关的 Redis Key 应设置的 TTL（秒）。
     *
     * <p><b>为什么需要它（单一事实来源）</b>：库存键 {@code stock:{sid}:{ttid}} 与
     * 限购键 {@code quota:{sid}:{uid}} 要覆盖的是<b>同一个</b>「放票 → 停售」周期。
     * 此前库存键按停售时间动态算、限购键却写死 48 小时常量，
     * 导致长窗口场次的限购在售卖中途失效。现在全部调用点都走本方法，口径统一。</p>
     *
     * <p><b>计算规则</b>：距停售剩余秒数 + 1 小时缓冲；
     * 停售时间未配置时兜底 7 天；已过停售时刻时兜底 1 小时
     * （留缓冲，让「刚停售后到达的请求」能读到明确的业务状态，而不是「Key 不存在」）。</p>
     *
     * <p>⚠️ <b>不要改回固定值</b>：本项目的售卖窗口<b>没有长度上限</b> ——
     * {@code SessionServiceImpl.validateTimeRange()} 只校验时间先后顺序
     * （放票 &lt; 开场、停售 &gt; 放票、停售 ≤ 场次结束），不校验跨度。
     * 实测存在 441 小时（18 天）的合法窗口（驾校考试类场次），任何固定值都会在长窗口下失效。</p>
     *
     * @return TTL 秒数，恒 &gt; 0
     */
    public long saleTtlSeconds() {
        if (saleEndTime == null) {
            return DEFAULT_SALE_TTL_SECONDS;
        }
        long remaining = Duration.between(LocalDateTime.now(), saleEndTime).getSeconds();
        return Math.max(remaining + SALE_TTL_BUFFER_SECONDS, SALE_TTL_BUFFER_SECONDS);
    }
}
