package com.smartreserve.config;

import com.baomidou.mybatisplus.core.handlers.MetaObjectHandler;
import lombok.extern.slf4j.Slf4j;
import org.apache.ibatis.reflection.MetaObject;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/**
 * MyBatis-Plus 字段自动填充处理器
 *
 * <p><b>职责</b>：在 INSERT / UPDATE 时自动填充 {@code createTime}、{@code updateTime}、
 * {@code deleted} 等公共字段，让业务代码不必每次手动 set。</p>
 *
 * <p><b>为什么需要它（设计决策解释）</b></p>
 * <ul>
 *   <li><b>消除重复代码</b>：每个 Service 都写 {@code entity.setCreateTime(LocalDateTime.now())}
 *       是纯粹的噪音，而且容易漏。</li>
 *   <li><b>保证一致性</b>：如果靠手动 set，有人用 {@code new Date()}、
 *       有人用 {@code LocalDateTime.now()}，还有人在批量插入时只给第一条赋值 ——
 *       自动填充从机制上杜绝了这类问题。</li>
 *   <li><b>与数据库 DEFAULT 的分工</b>：
 *       DB 的 {@code DEFAULT CURRENT_TIMESTAMP} 只在「字段未出现在 INSERT 语句中」时生效。
 *       MyBatis-Plus 的默认策略是<b>把非 null 字段全部拼进 SQL</b>，
 *       所以如果实体字段是 null，它会被拼成 {@code create_time = null}，
 *       反而让 DB 的 DEFAULT 失效。这就是必须用 MetaObjectHandler 的原因。</li>
 * </ul>
 *
 * <p><b>使用方式</b>：实体字段上标注注解即可</p>
 * <pre>{@code
 * @TableField(value = "create_time", fill = FieldFill.INSERT)
 * private LocalDateTime createTime;
 *
 * @TableField(value = "update_time", fill = FieldFill.INSERT_UPDATE)
 * private LocalDateTime updateTime;
 * }</pre>
 *
 * <p><b>⚠️ 重要注意事项</b></p>
 * <ol>
 *   <li><b>不适用于批量插入的某些场景</b>：MyBatis-Plus 的
 *       {@code saveBatch} 走的是 {@code insert} 语句，自动填充生效；
 *       但如果用自定义 XML 的 {@code INSERT ... SELECT} 则不会触发。</li>
 *   <li><b>严格填充 vs 宽松填充</b>：本实现采用「宽松」策略 ——
 *       仅当字段为 null 时才填充。这样业务代码在特殊场景下
 *       （如数据迁移时需要写入历史时间）仍可手动指定值覆盖默认行为。</li>
 *   <li><b>时间源</b>：使用应用服务器时间 {@code LocalDateTime.now()}。
 *       多实例部署时依赖 NTP 同步；若对时间精度要求极高，
 *       应改为从 DB 取时间（{@code SELECT NOW()}）或用雪花 ID 中的时间戳。</li>
 * </ol>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li>{@code FieldFill} 枚举：{@code INSERT}（仅插入）、{@code UPDATE}（仅更新）、
 *       {@code INSERT_UPDATE}（插入和更新都填充）。</li>
 *   <li>{@code MetaObject}：MyBatis 对实体对象的反射包装，
 *       提供 {@code getValue}/{@code setValue} 的通用访问能力，
 *       比直接反射更高效（内部有反射缓存）。</li>
 *   <li>{@code strictInsertFill} 与 {@code setFieldValByName} 的区别：
 *       前者会校验字段是否存在及是否已有值（严格模式），
 *       后者是直接赋值（宽松模式）。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Component
public class MyMetaObjectHandler implements MetaObjectHandler {

    /**
     * 创建时间字段名
     */
    private static final String FIELD_CREATE_TIME = "createTime";

    /**
     * 更新时间字段名
     */
    private static final String FIELD_UPDATE_TIME = "updateTime";

    /**
     * 逻辑删除字段名
     */
    private static final String FIELD_DELETED = "deleted";

    /**
     * 乐观锁版本字段名
     */
    private static final String FIELD_VERSION = "version";

    /**
     * 插入时自动填充。
     *
     * <p>填充内容：创建时间、更新时间（插入时二者相同）、逻辑删除标记、乐观锁版本号。</p>
     *
     * @param metaObject 元对象
     */
    @Override
    public void insertFill(MetaObject metaObject) {
        LocalDateTime now = LocalDateTime.now();

        // 宽松填充：仅当字段为 null 时才写入，允许业务代码手动指定值
        if (metaObject.hasSetter(FIELD_CREATE_TIME) && getFieldValByName(FIELD_CREATE_TIME, metaObject) == null) {
            setFieldValByName(FIELD_CREATE_TIME, now, metaObject);
        }
        if (metaObject.hasSetter(FIELD_UPDATE_TIME) && getFieldValByName(FIELD_UPDATE_TIME, metaObject) == null) {
            setFieldValByName(FIELD_UPDATE_TIME, now, metaObject);
        }
        // 逻辑删除标记：默认 0（未删除）
        if (metaObject.hasSetter(FIELD_DELETED) && getFieldValByName(FIELD_DELETED, metaObject) == null) {
            setFieldValByName(FIELD_DELETED, 0, metaObject);
        }
        // 乐观锁版本号：默认 0。
        // ⚠️ 注意：MyBatis-Plus 的 OptimisticLockerInnerInterceptor 只在 version 有值时才追加条件，
        // 若插入时为 null，后续更新会退化成「无锁更新」——必须在此初始化。
        if (metaObject.hasSetter(FIELD_VERSION) && getFieldValByName(FIELD_VERSION, metaObject) == null) {
            setFieldValByName(FIELD_VERSION, 0, metaObject);
        }
    }

    /**
     * 更新时自动填充。
     *
     * <p>⚠️ 只填充 {@code updateTime}，<b>不填充 createTime</b>。
     * 若在这里填充 createTime，会导致「每次更新都把创建时间改成当前时间」的经典 bug。</p>
     *
     * @param metaObject 元对象
     */
    @Override
    public void updateFill(MetaObject metaObject) {
        // 更新时间：无条件覆盖（每次更新都应刷新，不做 null 判断）
        if (metaObject.hasSetter(FIELD_UPDATE_TIME)) {
            setFieldValByName(FIELD_UPDATE_TIME, LocalDateTime.now(), metaObject);
        }
    }
}
