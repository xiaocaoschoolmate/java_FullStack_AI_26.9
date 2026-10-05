package com.smartreserve.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.annotation.JsonIgnore;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.io.Serial;
import java.time.LocalDateTime;

/**
 * 运营账号实体（对应表 t_ops_user）  承载 B 端运营人员的账号与角色信息
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("t_ops_user")
@Schema(description = "运营账号")
public class OpsUser extends BaseEntity {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 登录用户名。
     */
    @Schema(description = "登录用户名", example = "admin")
    private String username;

    /**
     * BCrypt 加密后的密码。
     *
     * <p>⚠️ <b>必须标注 {@code @JsonIgnore}</b>：防止查询接口意外把密码哈希返回给前端。
     * 虽然哈希不可逆，但暴露它会让攻击者获得离线爆破的机会。</p>
     *
     * <p>⚠️ 即使标注了 {@code @JsonIgnore}，在 {@code toString()} 中也会输出，
     * 所以日志里打印整个实体对象时要格外小心（Lombok 的 {@code @Data} 会生成含密码的 toString）。</p>
     */
    @JsonIgnore
    @Schema(hidden = true)
    private String passwordHash;

    /**
     * 真实姓名。
     * <p>用于审计日志展示「是谁做的操作」。
     * 只记录账号 ID 会让审计日志难以阅读，必须冗余姓名。</p>
     */
    @Schema(description = "真实姓名")
    private String realName;

    /**
     * 角色。
     * <p>1 超管 / 2 运营 / 3 客服 / 4 只读。</p>
     */
    @Schema(description = "角色：1超管 2运营 3客服 4只读", example = "2")
    private Integer role;

    /**
     * 账号状态。1 启用 / 0 禁用。
     */
    @Schema(description = "状态：1启用 0禁用", example = "1")
    private Integer status;

    /**
     * 最后登录时间。
     */
    @Schema(description = "最后登录时间")
    private LocalDateTime lastLoginTime;
}
