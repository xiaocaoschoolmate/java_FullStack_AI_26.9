package com.smartreserve.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.io.Serial;

/**
 * 操作审计日志实体（对应表 t_audit_log）
 *
 * <p><b>职责</b>：记录运营人员的每一次写操作，回答「是谁、在什么时候、改了什么」。</p>
 *
 * <p><b>一、为什么审计日志是「必须」而不是「可选」</b></p>
 * <table border="1">
 *   <tr><th>场景</th><th>没有审计日志的后果</th></tr>
 *   <tr><td>场次被误下架，用户投诉</td>
 *       <td>无法确定是谁操作的、什么时候操作的，只能全员背锅</td></tr>
 *   <tr><td>订单被强制取消，用户要求赔偿</td>
 *       <td>无法证明「是运营主动取消还是系统自动关闭」，责任无法划分</td></tr>
 *   <tr><td>数据被异常修改</td>
 *       <td>无法回放「改前是什么、改后是什么」，数据修复无从下手</td></tr>
 *   <tr><td>内部人员违规操作</td>
 *       <td>无证据，无法追责</td></tr>
 * </table>
 *
 * <p><b>二、⚠️ 三条设计原则</b></p>
 * <ol>
 *   <li><b>记录「变更前后快照」而不只是「操作了」</b>：
 *       只记「张三下架了场次 2001」不够，必须记
 *       「status: 30 → 60」才能回放和修复。</li>
 *   <li><b>写失败不能影响业务</b>：审计是旁路记录，
 *       它失败不应该让「下架场次」这个业务操作回滚。
 *       所以用<b>异步写入 + 失败降级到本地文件</b>。</li>
 *   <li><b>审计日志本身不可修改</b>：只 INSERT，不 UPDATE、不 DELETE。
 *       即使管理员也不能改 —— 否则审计就失去意义了。
 *       ⚠️ 本项目用逻辑删除字段是为了与 BaseEntity 保持一致，
 *       但业务上<b>禁止</b>对审计日志执行删除操作。</li>
 * </ol>
 *
 * <p><b>三、为什么冗余 {@code opsUserName}</b></p>
 * <ul>
 *   <li>审计日志需要<b>人能直接读懂</b>。只存 {@code ops_user_id} 的话，
 *       查日志还要 join 用户表，且若该账号后来被删除，就查不到名字了。</li>
 *   <li>这与「订单表冗余 {@code ticket_type_name}」是同一个思路：
 *       <b>历史凭证必须自包含，不依赖外部数据的存在性。</b></li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>JSON 列存快照</b>：{@code before_json} / {@code after_json} 用 JSON 类型，
 *       可以存任意结构的对象快照，不需要为每种业务定义不同的审计表。</li>
 *   <li>⚠️ <b>快照要脱敏</b>：如果被审计的对象包含密码、手机号等敏感字段，
 *       写入前必须过滤掉，否则审计日志会变成敏感信息的泄露渠道。</li>
 * </ul>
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
