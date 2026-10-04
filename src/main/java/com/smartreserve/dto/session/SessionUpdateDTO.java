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
 * 更新场次请求 DTO（运营端）  运营后台「编辑场次」的入参，只允许修改「非关键信息」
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
