package com.smartreserve.vo.session;

import com.smartreserve.common.enums.SessionStatus;
import com.smartreserve.entity.SessionInfo;
import com.smartreserve.entity.TicketType;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.io.Serial;
import java.io.Serializable;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 场次响应 VO  定义场次接口返回给前端的数据结构（含票种列表与实时库存）
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@Schema(description = "场次信息")
public class SessionVO implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 场次 ID。
     */
    @Schema(description = "场次ID")
    private Long id;

    /**
     * 场次编号。
     */
    @Schema(description = "场次编号", example = "S20260916A001")
    private String sessionNo;

    /**
     * 标题。
     */
    @Schema(description = "场次标题")
    private String title;

    /**
     * 封面图。
     */
    @Schema(description = "封面图地址")
    private String coverUrl;

    /**
     * 类目。
     */
    @Schema(description = "类目码", example = "1")
    private Integer category;

    /**
     * 场馆名称。
     */
    @Schema(description = "场馆名称")
    private String venueName;

    /**
     * 地址。
     */
    @Schema(description = "详细地址")
    private String address;

    /**
     * 场次开始时间。
     */
    @Schema(description = "场次开始时间")
    private LocalDateTime startTime;

    /**
     * 场次结束时间。
     */
    @Schema(description = "场次结束时间")
    private LocalDateTime endTime;

    /**
     * 放票时间。
     */
    @Schema(description = "放票开始时间")
    private LocalDateTime saleStartTime;

    /**
     * 停售时间。
     */
    @Schema(description = "停售时间")
    private LocalDateTime saleEndTime;

    /**
     * 总库存。
     */
    @Schema(description = "总库存", example = "500")
    private Integer totalStock;

    /**
     * <b>剩余库存（实时，来自 Redis）</b>。
     */
    @Schema(description = "剩余库存（实时）", example = "128")
    private Integer remainingStock;

    /**
     * 每人限购数。
     */
    @Schema(description = "每人限购数", example = "2")
    private Integer perUserLimit;

    /**
     * 场次状态码。
     */
    @Schema(description = "场次状态码", example = "30")
    private Integer status;

    /**
     * 场次状态文案（服务端提供）。
     */
    @Schema(description = "场次状态文案", example = "放票中")
    private String statusDesc;

    /**
     * 距离放票开始的剩余秒数（未开售时有值，便于前端做倒计时）。
     */
    @Schema(description = "距离放票剩余秒数（未开售时有值）")
    private Long countdownToSale;

    /**
     * <b>当前用户是否可以预约</b>（服务端综合判断）。
     */
    @Schema(description = "当前用户是否可预约")
    private Boolean canReserve;

    /**
     * 不可预约的原因（用于前端提示）。
     */
    @Schema(description = "不可预约原因", example = "预约尚未开始，请留意放票时间")
    private String cannotReserveReason;

    /**
     * 票种列表。
     */
    @Schema(description = "票种列表")
    private List<TicketItemVO> ticketTypes;

    /**
     * 从实体转换为 VO（不含库存与可预约状态，需调用方补充）。
     *
     * @param entity 场次实体
     * @return VO 对象
     */
    public static SessionVO from(SessionInfo entity) {
        if (entity == null) {
            return null;
        }
        SessionVO vo = new SessionVO();
        vo.setId(entity.getId());
        vo.setSessionNo(entity.getSessionNo());
        vo.setTitle(entity.getTitle());
        vo.setCoverUrl(entity.getCoverUrl());
        vo.setCategory(entity.getCategory());
        vo.setVenueName(entity.getVenueName());
        vo.setAddress(entity.getAddress());
        vo.setStartTime(entity.getStartTime());
        vo.setEndTime(entity.getEndTime());
        vo.setSaleStartTime(entity.getSaleStartTime());
        vo.setSaleEndTime(entity.getSaleEndTime());
        vo.setTotalStock(entity.getTotalStock());
        vo.setPerUserLimit(entity.getPerUserLimit());
        vo.setStatus(entity.getStatus());

        SessionStatus sessionStatus = SessionStatus.ofNullable(entity.getStatus());
        vo.setStatusDesc(sessionStatus == null ? "未知" : sessionStatus.getDesc());

        // 倒计时：距离开售还有多久（仅未开售时有意义）
        if (entity.getSaleStartTime() != null) {
            long seconds = java.time.Duration.between(
                    LocalDateTime.now(), entity.getSaleStartTime()).getSeconds();
            vo.setCountdownToSale(Math.max(0, seconds));
        }
        return vo;
    }

    /**
     * 票种项 VO（内部静态类）。
     */
    @Data
    @Schema(description = "票种项")
    public static class TicketItemVO implements Serializable {

        @Serial
        private static final long serialVersionUID = 1L;

        /**
         * 票种 ID。
         */
        @Schema(description = "票种ID")
        private Long id;

        /**
         * 票种名称。
         */
        @Schema(description = "票种名称", example = "成人票")
        private String name;

        /**
         * 单价（分）。
         */
        @Schema(description = "单价（分）", example = "5000")
        private Integer priceCent;

        /**
         * 单价（元，字符串）。
         */
        @Schema(description = "单价（元）", example = "50.00")
        private String priceYuan;

        /**
         * 剩余库存（实时）。
         */
        @Schema(description = "剩余库存（实时）", example = "128")
        private Integer remainingStock;

        /**
         * 票种类型码。
         */
        @Schema(description = "票种类型码", example = "3")
        private Integer ticketKind;

        /**
         * 票种类型文案。
         */
        @Schema(description = "票种类型文案", example = "可退票")
        private String ticketKindDesc;

        /**
         * 是否可预约（库存 > 0）。
         */
        @Schema(description = "是否可预约")
        private Boolean available;

        /**
         * 从实体转换。
         *
         * @param entity 票种实体
         * @return VO 对象
         */
        public static TicketItemVO from(TicketType entity) {
            if (entity == null) {
                return null;
            }
            TicketItemVO vo = new TicketItemVO();
            vo.setId(entity.getId());
            vo.setName(entity.getName());
            vo.setPriceCent(entity.getPriceCent());
            vo.setPriceYuan(String.format("%.2f",
                    (entity.getPriceCent() == null ? 0 : entity.getPriceCent()) / 100.0));
            vo.setTicketKind(entity.getTicketKind());

            com.smartreserve.common.enums.TicketKind kind =
                    com.smartreserve.common.enums.TicketKind.ofNullable(entity.getTicketKind());
            vo.setTicketKindDesc(kind == null ? "未知" : kind.getDesc());
            return vo;
        }
    }
}
