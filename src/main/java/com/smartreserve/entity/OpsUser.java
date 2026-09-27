package com.smartreserve.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.annotation.JsonIgnore;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.io.Serial;
import java.time.LocalDateTime;

/**
 * 运营账号实体（对应表 t_ops_user）
 *
 * <p><b>职责</b>：承载 B 端运营人员的账号与角色信息。</p>
 *
 * <p><b>设计决策一：为什么 C 端用户与运营账号分两张表</b></p>
 * <table border="1">
 *   <tr><th>维度</th><th>C端用户 t_user</th><th>运营账号 t_ops_user</th></tr>
 *   <tr><td>登录方式</td><td>手机号 + 验证码</td><td>用户名 + 密码（BCrypt）</td></tr>
 *   <tr><td>关键字段</td><td>风控等级、注册渠道</td><td>角色、真实姓名</td></tr>
 *   <tr><td>数据量级</td><td>百万级</td><td>几十个</td></tr>
 *   <tr><td>安全要求</td><td>防黄牛</td><td>防内部越权（需审计）</td></tr>
 * </table>
 * <p>合并成一张表的代价：会引入大量 nullable 字段（C 端用户没有 role，
 * 运营没有 riskLevel），且「C 端用户的查询」会频繁扫描到运营数据。
 * <b>字段差异大、数据量级差异大、安全模型不同 → 必须分表。</b></p>
 *
 * <p><b>设计决策二：为什么运营账号不用手机号登录</b></p>
 * <ul>
 *   <li>运营人员是内部员工，用统一用户名便于管理（入职/离职时批量处理）。</li>
 *   <li>运营账号需要更强的认证（密码 + 未来可能的 MFA），
 *       手机号+验证码的安全强度不足以保护「批量下架场次」「强制取消订单」这类高危操作。</li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>BCrypt 为什么比 MD5 安全</b>：
 *       ① 自带随机盐（每次加密结果不同，彩虹表失效）；
 *       ② 计算强度可调（{@code strength} 参数，默认 10，即 2^10 轮），
 *          可随硬件发展提升，让暴力破解成本始终高昂；
 *       ③ 慢哈希设计（约 100ms/次），正常登录无感，但让暴力破解变得不可行。
 *       ⚠️ MD5/SHA1 是「快哈希」，为校验完整性设计，<b>绝不能用于存密码</b>。</li>
 *   <li><b>{@code role} 用数字码而非权限表</b>：本项目角色是固定的 4 种，
 *       用数字码足够。若将来角色需要动态增删或做细粒度权限（RBAC），
 *       再引入 {@code t_role} / {@code t_permission} 表。</li>
 * </ul>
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
