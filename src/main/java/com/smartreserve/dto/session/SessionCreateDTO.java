package com.smartreserve.dto.session;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.io.Serial;
import java.io.Serializable;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 创建场次请求 DTO（运营端）  接收运营创建场次的参数，含嵌套的票种列表
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@Schema(description = "创建场次请求（运营端）")
public class SessionCreateDTO implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 场次标题。
     */
    @NotBlank(message = "场次标题不能为空")
    @Size(max = 128, message = "场次标题长度不能超过 128")
    @Schema(description = "场次标题", example = "9月20日上午 体检中心 A区",
            requiredMode = Schema.RequiredMode.REQUIRED)
    private String title;

    /**
     * 类目。
     */
    @NotNull(message = "类目不能为空")
    @Min(value = 1, message = "类目码不合法")
    @Max(value = 6, message = "类目码不合法")
    @Schema(description = "类目：1体检 2疫苗 3景区 4考场 5政务 6餐饮",
            example = "1", requiredMode = Schema.RequiredMode.REQUIRED)
    private Integer category;

    /**
     * 场馆名称。
     */
    @NotBlank(message = "场馆名称不能为空")
    @Size(max = 128, message = "场馆名称长度不能超过 128")
    @Schema(description = "场馆名称", requiredMode = Schema.RequiredMode.REQUIRED)
    private String venueName;

    /**
     * 详细地址。
     */
    @Size(max = 255, message = "地址长度不能超过 255")
    @Schema(description = "详细地址")
    private String address;

    /**
     * 封面图地址。
     */
    @Size(max = 255, message = "封面图地址长度不能超过 255")
    @Schema(description = "封面图地址")
    private String coverUrl;

    /**
     * 场次开始时间。
     */
    @NotNull(message = "场次开始时间不能为空")
    @Schema(description = "场次开始时间（yyyy-MM-dd HH:mm:ss）",
            requiredMode = Schema.RequiredMode.REQUIRED)
    private LocalDateTime startTime;

    /**
     * 场次结束时间。
     */
    @NotNull(message = "场次结束时间不能为空")
    @Schema(description = "场次结束时间（yyyy-MM-dd HH:mm:ss）",
            requiredMode = Schema.RequiredMode.REQUIRED)
    private LocalDateTime endTime;

    /**
     * <b>放票时间</b>。
     */
    @NotNull(message = "放票时间不能为空")
    @Schema(description = "放票开始时间（yyyy-MM-dd HH:mm:ss）",
            requiredMode = Schema.RequiredMode.REQUIRED)
    private LocalDateTime saleStartTime;

    /**
     * 停售时间。
     */
    @NotNull(message = "停售时间不能为空")
    @Schema(description = "停售时间（yyyy-MM-dd HH:mm:ss）",
            requiredMode = Schema.RequiredMode.REQUIRED)
    private LocalDateTime saleEndTime;

    /**
     * 每人限购数。
     */
    @NotNull(message = "每人限购数不能为空")
    @Min(value = 1, message = "限购数不能小于 1")
    @Max(value = 10, message = "限购数不能超过 10")
    @Schema(description = "每人限购数", example = "2", requiredMode = Schema.RequiredMode.REQUIRED)
    private Integer perUserLimit;

    /**
     * 预约规则快照（JSON）。
     */
    @Schema(description = "预约规则（JSON）",
            example = "{\"needRealName\":true,\"arriveAheadMinutes\":30,\"refundDeadlineHours\":24}")
    private String ruleJson;

    /**
     * 票种列表（<b>嵌套校验</b>）
     *
     * ⚠️ {@code @Valid} 必须加在这里，否则 {@code TicketItemDTO} 内部的
     * {@code @NotNull} 等注解不会生效。这是嵌套校验的关键
     */
    @Valid
    @NotEmpty(message = "至少需要一个票种")
    @Size(max = 10, message = "单场次票种数量不能超过 10")
    @Schema(description = "票种列表", requiredMode = Schema.RequiredMode.REQUIRED)
    private List<TicketItemDTO> ticketTypes;

    /**
     * 票种项 DTO（内部类）。
     *
     * <p><b>为什么用静态内部类而不是独立文件</b>：
     * 它<b>只服务于</b> {@code SessionCreateDTO}，独立成文件会让包结构变松散。
     * ⚠️ 必须是 {@code static} 内部类：非静态内部类会隐式持有外部类引用，
     * Jackson 反序列化时无法实例化。</p>
     */
    @Data
    @Schema(description = "票种项")
    public static class TicketItemDTO implements Serializable {

        @Serial
        private static final long serialVersionUID = 1L;

        /**
         * 票种名称。
         */
        @NotBlank(message = "票种名称不能为空")
        @Size(max = 64, message = "票种名称长度不能超过 64")
        @Schema(description = "票种名称", example = "成人票", requiredMode = Schema.RequiredMode.REQUIRED)
        private String name;

        /**
         * 票种编码。
         */
        @Size(max = 32, message = "票种编码长度不能超过 32")
        @Schema(description = "票种编码", example = "ADULT")
        private String code;

        /**
         * 单价（分）。
         */
        @NotNull(message = "单价不能为空")
        @Min(value = 0, message = "单价不能为负数")
        @Schema(description = "单价（分）", example = "5000", requiredMode = Schema.RequiredMode.REQUIRED)
        private Integer priceCent;

        /**
         * 库存。
         */
        @NotNull(message = "库存不能为空")
        @Min(value = 1, message = "库存至少为 1")
        @Schema(description = "总库存", example = "200", requiredMode = Schema.RequiredMode.REQUIRED)
        private Integer totalStock;

        /**
         * 票种类型。
         */
        @NotNull(message = "票种类型不能为空")
        @Min(value = 1, message = "票种类型不合法")
        @Max(value = 5, message = "票种类型不合法")
        @Schema(description = "票种类型：1免费 2付费 3可退 4会员专享 5凭证兑换",
                example = "3", requiredMode = Schema.RequiredMode.REQUIRED)
        private Integer ticketKind;

        /**
         * 票种差异化规则（JSON）。
         */
        @Schema(description = "票种差异化规则（JSON）",
                example = "{\"kind\":\"REFUNDABLE\",\"priceCent\":5000,\"refundDeadlineHours\":24}")
        private String specJson;
    }
}
