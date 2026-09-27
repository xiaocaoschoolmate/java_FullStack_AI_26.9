package com.smartreserve.dto.reservation;

import com.smartreserve.dto.common.PageQuery;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.io.Serial;
import java.time.LocalDateTime;

/**
 * 预约单列表查询 DTO
 *
 * <p><b>职责</b>：承载「我的预约」与「运营订单查询」的筛选条件。</p>
 *
 * <p><b>设计决策：为什么继承 {@code PageQuery} 而不是自己写分页字段</b></p>
 * <ul>
 *   <li>分页参数在所有列表接口完全一致，抽到基类后修改策略只需改一处。</li>
 *   <li>⚠️ 注意 Lombok 在继承场景下需要 {@code @EqualsAndHashCode(callSuper = true)}，
 *       否则生成的 equals 不含父类字段。</li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>条件构造器的「条件开关」用法</b>：本 DTO 的所有字段都可为空，
 *       Service 层用 {@code .eq(field != null, Entity::getField, field)} 动态拼接，
 *       一个方法支持所有筛选组合，避免写 N 个 if 分支。</li>
 *   <li><b>⚠️ 时间范围查询要防「索引失效」</b>：
 *       {@code WHERE create_time >= ? AND create_time < ?} 能走索引；
 *       而 {@code WHERE DATE(create_time) = ?} 因函数包裹列而<b>索引失效</b>，
 *       必须改写成范围查询。这是 SQL 优化的经典考点。</li>
 *   <li><b>{@code status} 用数字码</b>：与数据库一致，
 *       便于直接构造 {@code status BETWEEN 10 AND 19} 这类区间查询。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@EqualsAndHashCode(callSuper = true)
@Schema(description = "预约单列表查询条件")
public class ReservationQueryDTO extends PageQuery {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 订单状态筛选。
     * <p>⚠️ 该值由服务端根据「tab 类型」转换，<b>不接受前端任意传值</b> ——
     * 否则用户可以传 {@code status=90} 看到异常订单。</p>
     */
    @Schema(description = "订单状态码（不传表示全部）", example = "10")
    private Integer status;

    /**
     * 场次 ID 筛选。
     */
    @Schema(description = "场次ID筛选")
    private Long sessionId;

    /**
     * 订单号（精确查询）。
     */
    @Schema(description = "订单号（精确查询）")
    private String orderNo;

    /**
     * 用户 ID（<b>运营端使用</b>；C 端从登录态获取，忽略此字段）。
     *
     * <p>⚠️ <b>安全要点</b>：C 端查询「我的预约」时，
     * userId 必须从 JWT Token 中解析，<b>绝不能信任前端传的 userId</b> ——
     * 否则用户改一下参数就能看到别人的订单（水平越权漏洞）。
     * 该字段仅用于运营端按用户筛选。</p>
     */
    @Schema(description = "用户ID（仅运营端使用）")
    private Long userId;

    /**
     * 创建时间起（含）。
     */
    @Schema(description = "创建时间起（yyyy-MM-dd HH:mm:ss）")
    private LocalDateTime startTime;

    /**
     * 创建时间止（不含）。
     */
    @Schema(description = "创建时间止（yyyy-MM-dd HH:mm:ss）")
    private LocalDateTime endTime;
}
