package com.smartreserve.dto.common;

import com.smartreserve.common.constant.BizConstants;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Data;

import java.io.Serial;
import java.io.Serializable;

/**
 * 分页查询基类 DTO  承载分页参数，供所有列表查询 DTO 继承
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@Schema(description = "分页查询基础参数")
public class PageQuery implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 当前页码，从 1 开始。
     */
    @Min(value = 1, message = "页码不能小于 1")
    @Schema(description = "当前页码，从 1 开始", example = "1", defaultValue = "1")
    private Long current = BizConstants.DEFAULT_PAGE_CURRENT;

    /**
     * 每页条数。
     *
     */
    @Min(value = 1, message = "每页条数不能小于 1")
    @Max(value = 100, message = "每页条数不能超过 100")
    @Schema(description = "每页条数（最大 100）", example = "20", defaultValue = "20")
    private Long size = BizConstants.DEFAULT_PAGE_SIZE;

    /**
     * 获取当前页码，null 时返回默认值。
     *
     * @return 有效页码
     */
    public long safeCurrent() {
        return current == null || current < 1 ? BizConstants.DEFAULT_PAGE_CURRENT : current;
    }

    /**
     * 获取每页条数，null 或超限时返回安全值。
     *
     * @return 有效每页条数
     */
    public long safeSize() {
        if (size == null || size < 1) {
            return BizConstants.DEFAULT_PAGE_SIZE;
        }
        return Math.min(size, BizConstants.MAX_PAGE_SIZE);
    }
}
