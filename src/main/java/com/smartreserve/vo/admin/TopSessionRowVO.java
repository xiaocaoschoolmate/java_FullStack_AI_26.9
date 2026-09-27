package com.smartreserve.vo.admin;

import lombok.Data;

import java.io.Serial;
import java.io.Serializable;

/**
 * 预聚合表的「热门场次」聚合结果（Mapper 行映射用）。
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
public class TopSessionRowVO implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    private Long sessionId;

    private Long orderCnt;

    private Long paidAmountCent;
}