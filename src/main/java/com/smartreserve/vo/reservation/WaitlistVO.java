package com.smartreserve.vo.reservation;

import com.smartreserve.common.enums.WaitlistStatus;
import com.smartreserve.entity.Waitlist;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.io.Serial;
import java.io.Serializable;
import java.time.LocalDateTime;

/**
 * 候补信息 VO
 *
 * <p><b>【在业务链路中的位置和作用】</b>：
 * 「候补状态查询」接口的响应体，让用户知道「我排在第几位、还要等多久」。</p>
 *
 * <p><b>【涉及的技术原理】</b>：
 * {@code queuePosition} 由服务端通过 Redis {@code ZRANK} 计算 ——
 * 这是 ZSet 相对于 List 的核心优势：<b>O(logN) 就能算出任意成员的排名</b>。
 * 若用 List 实现队列，「查我排第几」需要遍历整个列表（O(N)）。</p>
 *
 * <p><b>【业务边界处理】</b>
 * <ul>
 *   <li>Redis 中查不到排名（ZSet 丢失）时，{@code queuePosition} 返回 null，
 *       前端展示为「排队中」而不显示具体位次 —— 不显示好过显示错误的位次。</li>
 *   <li>已递补的用户（status=2）不再计算排名，改为展示 {@code expireTime} 倒计时。</li>
 * </ul>
 *
 * <p><b>【并发扩大 10 倍会先出什么问题】</b>：
 * {@code ZRANK} 本身是 O(logN)，但<b>每个用户每次刷新都查一次</b>，
 * 若有 10 万人在不断刷新候补位次，会产生 10 万次/秒的 Redis 查询。
 * <b>应对</b>：① 前端限制刷新频率（如 10 秒一次）；
 * ② 服务端对查询结果做短 TTL 缓存（如 5 秒），
 * 因为位次变化本来就不需要秒级实时。</p>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@Schema(description = "候补信息")
public class WaitlistVO implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 候补记录 ID。
     */
    @Schema(description = "候补记录ID")
    private Long id;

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
     * 票种名称。
     */
    @Schema(description = "票种名称")
    private String ticketTypeName;

    /**
     * 候补状态码。
     */
    @Schema(description = "候补状态码：1排队中 2已递补待支付 3已成功 4已过期 5已放弃", example = "1")
    private Integer status;

    /**
     * 候补状态文案（服务端提供）。
     */
    @Schema(description = "候补状态文案", example = "排队中")
    private String statusDesc;

    /**
     * 队列位次（从 1 开始，仅「排队中」时有值）。
     */
    @Schema(description = "队列位次（从 1 开始）", example = "37")
    private Long queuePosition;

    /**
     * 当前队列总人数。
     */
    @Schema(description = "当前队列总人数", example = "1520")
    private Long queueSize;

    /**
     * 递补后的支付截止时间（仅「已递补待支付」时有值）。
     */
    @Schema(description = "递补后支付截止时间")
    private LocalDateTime expireTime;

    /**
     * 递补后剩余支付秒数（服务端计算）。
     */
    @Schema(description = "递补后剩余支付秒数", example = "243")
    private Long countdownSeconds;

    /**
     * 加入候补的时间。
     */
    @Schema(description = "加入候补时间")
    private LocalDateTime createTime;

    /**
     * 从实体转换为 VO。
     *
     * @param entity 候补实体
     * @return VO 对象
     */
    public static WaitlistVO from(Waitlist entity) {
        if (entity == null) {
            return null;
        }
        WaitlistVO vo = new WaitlistVO();
        vo.setId(entity.getId());
        vo.setSessionId(entity.getSessionId());
        vo.setTicketTypeId(entity.getTicketTypeId());
        vo.setStatus(entity.getStatus());
        vo.setCreateTime(entity.getCreateTime());
        vo.setExpireTime(entity.getExpireTime());

        WaitlistStatus status = WaitlistStatus.ofNullable(entity.getStatus());
        vo.setStatusDesc(status == null ? "未知" : status.getDesc());

        // 递补待支付时，计算剩余秒数（服务端算，前端只做倒数）
        if (status == WaitlistStatus.PROMOTED && entity.getExpireTime() != null) {
            long seconds = java.time.Duration.between(
                    LocalDateTime.now(), entity.getExpireTime()).getSeconds();
            vo.setCountdownSeconds(Math.max(seconds, 0));
        }
        return vo;
    }
}
