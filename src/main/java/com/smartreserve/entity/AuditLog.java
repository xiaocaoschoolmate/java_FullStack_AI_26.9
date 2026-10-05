package com.smartreserve.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.io.Serial;

/**
 * 操作审计日志实体（对应表 t_audit_log）  记录运营人员的每一次写操作，回答「是谁、在什么时候、改了什么」
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@EqualsAndHashCode(callSuper =   true)
@TableName("t_audit_log")
@Schema(description = "操作审计日志")
public class AuditLog extends BaseEntity {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 操作人（运营账号 ID）。
     */
    @Schema(description = "操作人（运营账号ID）")
    private Long opsUserId;

    /**
     * 操作人姓名（冗余，保证审计日志可读且自包含）。
     */
    @Schema(description = "操作人姓名")
    private String opsUserName;

    /**
     * 动作标识，如 {@code SESSION_PUBLISH} / {@code ORDER_FORCE_CANCEL}。
     */
    @Schema(description = "动作标识", example = "SESSION_PUBLISH")
    private String action;

    /**
     * 操作对象类型，如 {@code SESSION} / {@code ORDER}。
     */
    @Schema(description = "操作对象类型", example = "SESSION")
    private String targetType;

    /**
     * 操作对象 ID。
     */
    @Schema(description = "操作对象ID")
    private Long targetId;

    /**
     * 变更前快照（JSON）。
     */
    @Schema(description = "变更前快照（JSON）")
    private String beforeJson;

    /**
     * 变更后快照（JSON）。
     */
    @Schema(description = "变更后快照（JSON）")
    private String afterJson;

    /**
     * 操作 IP。
     */
    @Schema(description = "操作IP")
    private String ip;

    /**
     * 操作结果：1 成功 / 0 失败。
     */
    @Schema(description = "操作结果：1成功 0失败", example = "1")
    private Integer result;

    /**
     * 失败原因（成功时为 null）。
     */
    @Schema(description = "失败原因")
    private String errorMsg;
}
