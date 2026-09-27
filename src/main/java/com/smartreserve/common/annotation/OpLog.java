package com.smartreserve.common.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 操作审计注解
 *
 * <p><b>职责</b>：标注在运营端的写操作方法上，由 {@code OpLogAspect} 切面自动记录审计日志。</p>
 *
 * <p><b>一、为什么用「注解 + AOP」而不是「在方法里手动写日志」</b></p>
 * <table border="1">
 *   <tr><th>方案</th><th>问题</th></tr>
 *   <tr><td>每个方法里手动 {@code auditLogService.save(...)}</td>
 *       <td>❌ 样板代码污染业务逻辑；
 *           ❌ 新增接口时容易漏写；
 *           ❌ 各处的日志内容格式不一致，查询困难</td></tr>
 *   <tr><td><b>注解 + AOP（本项目）</b></td>
 *       <td>✅ 业务代码只需一行注解，零侵入；
 *           ✅ 格式统一，由切面保证；
 *           ✅ 可以通过「搜索注解」快速统计「哪些操作被审计了」</td></tr>
 * </table>
 *
 * <p><b>二、⚠️ 哪些操作必须加审计（判断标准）</b></p>
 * <table border="1">
 *   <tr><th>操作类型</th><th>是否审计</th><th>理由</th></tr>
 *   <tr><td>创建/发布/下架场次</td><td>✅ 必须</td>
 *       <td>影响大量用户，出问题影响面大</td></tr>
 *   <tr><td>强制取消订单、人工修正库存</td><td>✅ 必须</td>
 *       <td>涉及用户利益与资金，必须留痕</td></tr>
 *   <tr><td>修改票种价格</td><td>✅ 必须</td><td>直接影响收入</td></tr>
 *   <tr><td>登录 / 登出</td><td>✅ 建议</td>
 *       <td>安全审计需要（异常时间、异常 IP 登录）</td></tr>
 *   <tr><td>查询列表、查看详情</td><td>❌ 不要</td>
 *       <td>读操作量极大，全审计会让日志表爆炸，
 *           且读操作无「变更」可记录</td></tr>
 *   <tr><td>导出数据</td><td>⚠️ 看情况</td>
 *       <td>导出本身是读操作，但「谁导出了全量用户数据」是重要的安全事件，
 *           建议单独记录（记录导出条件与条数，不记录内容）</td></tr>
 * </table>
 * <p><b>判断标准</b>：<b>「这个操作出错后，是否需要回答『是谁干的』」</b>——
 * 需要就审计，不需要就别加（避免日志表膨胀）。</p>
 *
 * <p><b>三、⚠️ 注解为什么要标注 {@code @Retention(RUNTIME)}</b></p>
 * <ul>
 *   <li>Java 注解有三种保留策略：
 *       {@code SOURCE}（编译后丢弃）、{@code CLASS}（保留在 class 文件但运行期不可读）、
 *       {@code RUNTIME}（运行期可通过反射读取）。</li>
 *   <li>AOP 切面需要在<b>运行时</b>通过反射读取注解信息，
 *       所以必须是 {@code RUNTIME}。写成 {@code CLASS} 的话切面读不到，
 *       表现为「注解加了但完全没生效」——这是很隐蔽的坑。</li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li>{@code @Target(ElementType.METHOD)}：限制只能标注在方法上。
 *       如果允许标注在类上，切点表达式会复杂很多（需要区分类级与方法级）。</li>
 *   <li>{@code @Documented}：让注解出现在 Javadoc 中，便于团队查阅。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface OpLog {

    /**
     * 动作标识（必填）。
     *
     * <p>命名规范：{@code 模块_动作}，全大写下划线分隔。
     * 如 {@code SESSION_PUBLISH}、{@code ORDER_FORCE_CANCEL}。</p>
     *
     * <p>⚠️ 不要用中文：动作标识会被用于日志检索与统计，
     * 中文在 URL 编码、日志分析工具中处理起来很麻烦。
     * 中文描述放在 {@link #description()} 里。</p>
     *
     * @return 动作标识
     */
    String action();

    /**
     * 操作对象类型（如 {@code SESSION} / {@code ORDER} / {@code TICKET_TYPE}）。
     *
     * @return 对象类型
     */
    String targetType() default "";

    /**
     * 操作描述（中文，用于人工阅读审计日志）。
     *
     * @return 描述
     */
    String description() default "";

    /**
     * 是否记录方法参数作为「变更前快照」。
     *
     * <p>⚠️ 默认为 true。若参数包含敏感信息（如密码、身份证号），
     * 应设为 false，或在切面中做脱敏处理。</p>
     *
     * @return true 表示记录
     */
    boolean recordParams() default true;

    /**
     * 是否记录返回值作为「变更后快照」。
     *
     * <p>⚠️ 返回值可能是大对象（如整个场次实体），记录会让日志体积膨胀。
     * 若方法返回大对象，建议设为 false，只记动作本身。</p>
     *
     * @return true 表示记录
     */
    boolean recordResult() default false;
}
