package com.smartreserve.vo.admin;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.io.Serial;
import java.io.Serializable;

/**
 * 运营看板 - 热门场次 VO
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@Schema(description = "热门场次")
public class TopSessionVO implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    @Schema(description = "场次ID")
    private Long sessionId;

    @Schema(description = "场次标题")
    private String title;

    @Schema(description = "下单量")
    private Long orderCount;
}