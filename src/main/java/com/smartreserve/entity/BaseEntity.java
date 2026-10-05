package com.smartreserve.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.Version;
import com.fasterxml.jackson.annotation.JsonIgnore;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.io.Serial;
import java.io.Serializable;
import java.time.LocalDateTime;

/**
 * 实体基类  抽取所有表共有的 5 个字段（主键、创建时间、更新时间、逻辑删除、乐观锁版本），
 *      避免在每个实体里重复声明
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
public abstract class BaseEntity implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 主键 ID。
     *
     * <p>{@code IdType.ASSIGN_ID} 表示由 MyBatis-Plus 用雪花算法生成。
     * ⚠️ 该值序列化为 JSON 时会变成字符串（见 {@code JacksonConfig}），
     * 因为 19 位的雪花 ID 超出 JavaScript 的安全整数范围。</p>
     */
    @TableId(value = "id", type = IdType.ASSIGN_ID)
    @Schema(description = "主键ID（雪花算法生成）", example = "1859238472938472938")
    private Long id;

    /**
     * 创建时间。
     * <p>{@code fill = FieldFill.INSERT} 表示插入时由 {@code MyMetaObjectHandler} 自动填充。</p>
     */
    @TableField(value = "create_time", fill = FieldFill.INSERT)
    @Schema(description = "创建时间")
    private LocalDateTime createTime;

    /**
     * 更新时间。
     * <p>{@code FieldFill.INSERT_UPDATE} 表示插入与更新时都自动填充。</p>
     */
    @TableField(value = "update_time", fill = FieldFill.INSERT_UPDATE)
    @Schema(description = "更新时间")
    private LocalDateTime updateTime;

    /**
     * 逻辑删除标记：0 未删除，1 已删除。
     *
     * <p>{@code @TableLogic} 会让 MyBatis-Plus 自动：
     * ① 查询时追加 {@code WHERE deleted = 0}；
     * ② 删除操作转换为 {@code UPDATE ... SET deleted = 1}。</p>
     *
     * <p>⚠️ 标注 {@code @JsonIgnore} 是因为它是内部实现字段，不应暴露给前端。</p>
     */
    @TableLogic
    @TableField(value = "deleted", select = false)
    @JsonIgnore
    @Schema(hidden = true)
    private Integer deleted;

    /**
     * 乐观锁版本号。
     *
     * <p>更新时 MyBatis-Plus 会生成 {@code SET version = version + 1 WHERE id = ? AND version = ?}，
     * 影响行数为 0 说明并发冲突。</p>
     *
     * <p>⚠️ 本项目订单状态机的 CAS 更新<b>不依赖</b> version 字段，
     * 而是直接用 {@code WHERE status = ?} 做条件更新 ——
     * 因为「状态」本身就是最精确的并发控制条件，比版本号语义更清晰。
     * version 字段用于其他实体的常规并发保护（如运营同时编辑同一场次）。</p>
     */
    @Version
    @TableField(value = "version")
    @Schema(description = "乐观锁版本号")
    private Integer version;
}
