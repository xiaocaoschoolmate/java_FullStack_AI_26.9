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
 * 实体基类
 *
 * <p><b>职责</b>：抽取所有表共有的 5 个字段（主键、创建时间、更新时间、逻辑删除、乐观锁版本），
 * 避免在每个实体里重复声明。</p>
 *
 * <p><b>一、为什么用继承而不是「每个实体自己写」或「用组合」</b></p>
 * <table border="1">
 *   <tr><th>方案</th><th>评价</th></tr>
 *   <tr><td>每个实体自己写 5 个字段</td>
 *       <td>❌ 20 张表 × 5 字段 = 100 处重复；改一处要改 20 个文件，必然漏</td></tr>
 *   <tr><td>用组合（{@code private BaseEntity base;}）</td>
 *       <td>❌ MyBatis-Plus 不认嵌套对象的字段映射，需要额外配置；
 *           且业务代码里要写 {@code order.getBase().getId()}，非常啰嗦</td></tr>
 *   <tr><td><b>用继承</b></td>
 *       <td>✅ MyBatis-Plus 原生支持父类字段映射；Lombok 的 {@code @Data} 会为父类字段生成 getter/setter</td></tr>
 * </table>
 *
 * <p><b>二、五个公共字段的设计理由</b></p>
 * <table border="1">
 *   <tr><th>字段</th><th>设计理由</th></tr>
 *   <tr><td>{@code id}（雪花算法）</td>
 *       <td>① 分布式友好（多实例不会冲突）；
 *           ② <b>不暴露业务量</b>（自增 ID 会让竞争对手通过 ID 增长推算你的订单量）；
 *           ③ 趋势递增，对 InnoDB 聚簇索引友好（比 UUID 的随机写性能好得多）</td></tr>
 *   <tr><td>{@code createTime}</td>
 *       <td>审计基础字段；「我的预约」列表要按它倒序排</td></tr>
 *   <tr><td>{@code updateTime}</td>
 *       <td>排查「这条数据什么时候被改的」；也是乐观锁的辅助观测手段</td></tr>
 *   <tr><td>{@code deleted}（逻辑删除）</td>
 *       <td>⚠️ <b>订单是财务凭证，绝不能物理删除</b>。
 *           逻辑删除保证历史数据可追溯，同时对外不可见</td></tr>
 *   <tr><td>{@code version}（乐观锁）</td>
 *       <td>并发更新保护。本项目订单状态机的 CAS 更新就依赖它</td></tr>
 * </table>
 *
 * <p><b>三、⚠️ 逻辑删除的三个坑（必须知道）</b></p>
 * <ol>
 *   <li><b>唯一索引失效</b>：逻辑删除后，被删记录仍占用唯一索引。
 *       例如用户注销后重新注册同一手机号，会因 {@code uk_mobile} 冲突而失败。
 *       <b>解决方案</b>：唯一索引加入 {@code deleted} 列（本项目采用），
 *       或删除时把手机号改写为 {@code 13800000000_deleted_1234567890}。</li>
 *   <li><b>查询必须带条件</b>：MyBatis-Plus 的 {@code @TableLogic} 会自动为
 *       查询/更新追加 {@code deleted = 0}，但<b>手写 XML 的 SQL 不会自动追加</b>，
 *       必须自己写。</li>
 *   <li><b>统计数据要小心</b>：若用原生 SQL 统计「总用户数」，
 *       忘记带 {@code deleted = 0} 会把已注销用户也算进去。</li>
 * </ol>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>雪花算法（Snowflake）</b>：64 位 Long = 1 位符号位 + 41 位时间戳（约 69 年）
 *       + 10 位机器 ID（1024 个节点）+ 12 位序列号（每毫秒 4096 个 ID）。
 *       ⚠️ 依赖机器时钟，若发生<b>时钟回拨</b>会生成重复 ID，
 *       MyBatis-Plus 的默认实现做了回拨检测与等待。</li>
 *   <li><b>{@code @JsonIgnore} 用在 {@code deleted} 上</b>：内部字段不应暴露给前端，
 *       减少无意义的响应体体积，也避免前端误用。</li>
 *   <li><b>{@code @Version} 的生效条件</b>：必须注册 {@code OptimisticLockerInnerInterceptor}
 *       （已在 {@code MybatisPlusConfig} 中配置），且<b>更新时必须带 id</b>，
 *       否则插件无法构造 {@code WHERE id = ? AND version = ?} 条件。</li>
 * </ul>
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
