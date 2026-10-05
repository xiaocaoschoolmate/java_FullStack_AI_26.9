package com.smartreserve.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.io.Serial;
import java.time.LocalDateTime;

/**
 * 幂等记录实体（对应表 t_idempotent_record）  持久化「某次业务请求已经执行过」的标记与执行结果，
 *    保证重复请求返回首次结果，而不是重复执行
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("t_idempotent_record")
@Schema(description = "幂等记录")
public class IdempotentRecord extends BaseEntity {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 业务类型（幂等命名空间）
     * <p>如 {@code RESERVATION_SUBMIT} / {@code PAYMENT_CREATE}。</p>
     */
    @Schema(description = "业务类型", example = "RESERVATION_SUBMIT")
    private String bizType;

    /**
     * 幂等键（通常为 {@code userId + ":" + requestId}）
     */
    @Schema(description = "幂等键")
    private String bizKey;

    /**
     * 首次执行的返回结果（JSON）
     * <p>重复请求直接返回该结果，保证「连点两次看到同一个订单号」。</p>
     */
    @Schema(description = "首次执行的返回结果（JSON）")
    private String resultJson;

    /**
     * 过期时间（用于定期清理，避免表无限膨胀）
     */
    @Schema(description = "过期时间")
    private LocalDateTime expireTime;
}
