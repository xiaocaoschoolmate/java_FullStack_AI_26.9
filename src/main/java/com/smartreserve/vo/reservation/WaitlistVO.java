package com.smartreserve.vo.reservation;

import com.smartreserve.common.enums.WaitlistStatus;
import com.smartreserve.entity.Waitlist;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.io.Serial;
import java.io.Serializable;
import java.time.LocalDateTime;

/**
 * 候补信息 VO  「候补状态查询」接口的响应体，让用户知道「我排在第几位、还要等多久」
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
