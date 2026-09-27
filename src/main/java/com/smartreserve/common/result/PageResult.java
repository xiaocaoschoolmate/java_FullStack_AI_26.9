package com.smartreserve.common.result;

import com.baomidou.mybatisplus.core.metadata.IPage;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.experimental.Accessors;

import java.io.Serial;
import java.io.Serializable;
import java.util.Collections;
import java.util.List;
import java.util.function.Function;

/**
 * 分页结果包装类
 *
 * <p><b>职责</b>：屏蔽持久层分页对象（MyBatis-Plus 的 {@code IPage} / PageHelper 的 {@code PageInfo}），
 * 让 Controller 层不直接暴露 ORM 框架的类，前端也只需对接一种分页结构。</p>
 *
 * <p><b>为什么不直接把 {@code IPage} 返回给前端（设计决策解释）</b>：</p>
 * <ol>
 *   <li><b>解耦</b>：{@code IPage} 是 MyBatis-Plus 的类型，直接返回意味着「换 ORM 就要改前端」，
 *       也意味着 ORM 的字段变更会意外泄漏成接口变更。</li>
 *   <li><b>收敛字段</b>：{@code IPage} 序列化后会带出 {@code searchCount}、{@code optimizeCountSql}
 *       等内部字段，对前端是噪音。</li>
 *   <li><b>便于统一改造</b>：未来要做「游标分页」或「无限滚动」时，只需改这一个类。</li>
 * </ol>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li>{@code of(IPage, Function)} 泛型方法：把「实体分页」转换成「VO 分页」，
 *       避免在 Service 里手写循环 copy 的重复代码。</li>
 *   <li>{@code Function<T, R>}：JDK 8 函数式接口，配合方法引用
 *       （如 {@code PageResult.of(page, this::toVO)}）使用非常简洁。</li>
 * </ul>
 *
 * @param <T> 记录类型（通常是 VO）
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@Accessors(chain = true)
@Schema(description = "分页结果")
public class PageResult<T> implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 总记录数。前端据此计算总页数、显示「共 N 条」。
     */
    @Schema(description = "总记录数", example = "128")
    private Long total;

    /**
     * 当前页码，从 1 开始。
     * <p>⚠️ 约定：对外统一从 1 开始，内部（MyBatis-Plus）也是 1 开始，避免 +1/-1 转换错误。</p>
     */
    @Schema(description = "当前页码，从 1 开始", example = "1")
    private Long current;

    /**
     * 每页条数。
     * <p>⚠️ 服务端必须对 size 做上限校验（如最大 100），否则恶意传 size=100000 会造成慢查询与 OOM。</p>
     */
    @Schema(description = "每页条数", example = "20")
    private Long size;

    /**
     * 总页数。
     */
    @Schema(description = "总页数", example = "7")
    private Long pages;

    /**
     * 当前页数据列表。
     * <p>⚠️ 空结果时返回空集合而不是 null，避免前端判空遗漏导致页面崩溃。</p>
     */
    @Schema(description = "当前页数据列表")
    private List<T> records;

    /**
     * 私有构造器，强制走静态工厂方法。
     */
    private PageResult() {
    }

    /**
     * 从 MyBatis-Plus 的分页对象构建分页结果（<b>不做类型转换</b>）。
     *
     * <p>使用场景：Service 内部传递、或 Controller 直接返回 Entity 的场景
     * （⚠️ 不推荐对外直接返回 Entity，见 {@link #of(IPage, Function)} 的说明）。</p>
     *
     * @param page MyBatis-Plus 分页对象
     * @param <T>  记录类型
     * @return 分页结果
     */
    public static <T> PageResult<T> of(IPage<T> page) {
        PageResult<T> result = new PageResult<>();
        copyPageMeta(page, result);
        List<T> records = page.getRecords();
        // 空集合而非 null，前端无需判空
        result.setRecords(records == null || records.isEmpty() ? Collections.emptyList() : records);
        return result;
    }

    /**
     * 从 MyBatis-Plus 的分页对象构建分页结果，并将记录逐条转换为目标类型。
     *
     * <p><b>为什么需要转换</b>：持久层返回的是 Entity（与数据库表一一对应，含
     * {@code deleted}、{@code version} 等内部字段），对外应返回 VO（只含前端需要的字段）。</p>
     *
     * <p><b>⚠️ 泛型设计说明</b>：这里用两个类型参数 {@code <S, T>}，
     * 源类型与目标类型分开声明，因此可以<b>直接传方法引用</b>：</p>
     * <pre>{@code
     * // 推荐用法：方法引用，简洁且类型安全
     * PageResult<SessionVO> vo = PageResult.of(entityPage, SessionVO::from);
     *
     * // 也可以传 lambda
     * PageResult<SessionVO> vo = PageResult.of(entityPage, e -> {
     *     SessionVO v = SessionVO.from(e);
     *     v.setSessionTitle(...);   // 补充其他表的数据
     *     return v;
     * });
     * }</pre>
     * <p>⚠️ 若把签名写成 {@code Function<Object, T>}，则方法引用无法直接使用
     * （需要显式强转），用起来非常别扭。这是泛型设计中很常见的一个坑。</p>
     *
     * @param page      MyBatis-Plus 分页对象（承载 total/current/size/pages 与 records）
     * @param converter 单条记录转换函数
     * @param <S>       源记录类型（通常是 Entity）
     * @param <T>       目标记录类型（通常是 VO）
     * @return 分页结果
     */
    public static <S, T> PageResult<T> of(IPage<S> page, Function<S, T> converter) {
        PageResult<T> result = new PageResult<>();
        copyPageMeta(page, result);

        List<S> source = page.getRecords();
        if (source == null || source.isEmpty()) {
            result.setRecords(Collections.emptyList());
            return result;
        }
        result.setRecords(source.stream().map(converter).toList());
        return result;
    }

    /**
     * 复制分页元信息（total / current / size / pages）。
     *
     * <p>抽取成私有方法避免在多个重载里重复四行 setter ——
     * 后续若增加分页字段（如 {@code hasNext}），只需改这一处。</p>
     *
     * @param page   源分页对象
     * @param target 目标分页结果
     */
    private static void copyPageMeta(IPage<?> page, PageResult<?> target) {
        target.setTotal(page.getTotal());
        target.setCurrent(page.getCurrent());
        target.setSize(page.getSize());
        target.setPages(page.getPages());
    }

    /**
     * 构建一个空分页结果。
     * <p>使用场景：前置校验发现无需查库时（如查询条件本身为空），
     * 直接返回空页，避免一次无意义的数据库往返。</p>
     *
     * @param current 当前页码
     * @param size    每页条数
     * @param <T>     记录类型
     * @return 空分页结果
     */
    public static <T> PageResult<T> empty(long current, long size) {
        PageResult<T> result = new PageResult<>();
        result.setTotal(0L);
        result.setCurrent(current);
        result.setSize(size);
        result.setPages(0L);
        result.setRecords(Collections.emptyList());
        return result;
    }
}
