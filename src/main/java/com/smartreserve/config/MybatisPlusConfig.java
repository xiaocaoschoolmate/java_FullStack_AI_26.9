package com.smartreserve.config;

import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.BlockAttackInnerInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.OptimisticLockerInnerInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * MyBatis-Plus 配置
 *
 * <p><b>职责</b>：装配 MyBatis-Plus 的插件链，为持久层提供分页、乐观锁、
 * 防全表更新、非法 SQL 检测等横切能力。</p>
 *
 * <p><b>⚠️ 插件注册顺序极其重要（这是最容易踩的坑）</b></p>
 * <p>MyBatis-Plus 的插件链是<b>责任链模式</b>，按添加顺序依次执行。
 * 正确顺序必须是：</p>
 * <pre>
 *   多租户 → 动态表名 → 分页 → 乐观锁 → 防全表更新 → 非法SQL
 * </pre>
 * <p><b>为什么分页必须排在乐观锁前面</b>：
 * 分页插件会改写 SQL（追加 LIMIT），若乐观锁插件先执行，
 * 它解析到的 SQL 还没有 LIMIT，会导致某些场景下分页与版本号更新冲突。
 * 官方文档明确要求「分页插件必须在其他会改写 SQL 的插件之前」。</p>
 *
 * <p><b>各插件的作用与必要性</b></p>
 * <table border="1">
 *   <tr><th>插件</th><th>作用</th><th>本项目为什么需要</th></tr>
 *   <tr><td>PaginationInnerInterceptor</td><td>物理分页</td>
 *       <td>「我的预约列表」「运营订单列表」都需要分页。
 *           ⚠️ 必须显式引入 mybatis-plus-jsqlparser 依赖，否则启动报 ClassNotFoundException</td></tr>
 *   <tr><td>OptimisticLockerInnerInterceptor</td><td>乐观锁</td>
 *       <td>场次/票种的并发编辑（运营同时改同一场次），
 *           以及订单状态机 CAS 的版本号控制</td></tr>
 *   <tr><td>BlockAttackInnerInterceptor</td><td>防止全表更新/删除</td>
 *       <td>⚠️ <b>极其重要</b>：拦截没有 WHERE 条件的 UPDATE/DELETE。
 *           线上「忘记加 WHERE 导致全表数据被清空」是高频事故，
 *           这个插件能在执行前直接抛出异常</td></tr>
 * </table>
 * <p>⚠️ 关于「非法 SQL 检测」（{@code IllegalSqlInnerInterceptor}）：
 * MyBatis-Plus 3.5.9 已移除该类。它原本用于检测全表扫描、笛卡尔积等，
 * 但会对每条 SQL 做语法分析（有性能开销）。本项目不引入，
 * 全表更新/删除的风险已由 {@code BlockAttackInnerInterceptor} 覆盖。</p>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>{@code @Configuration} + {@code @Bean}</b>：把插件注册到 Spring 容器，
 *       MyBatis-Plus 的自动配置会收集容器中所有 {@code Interceptor} 类型的 Bean 并装配。</li>
 *   <li><b>{@code PaginationInnerInterceptor} 的构造参数</b>：
 *       {@code DbType.MYSQL} 告诉插件使用 MySQL 的 LIMIT 语法生成分页 SQL。
 *       ⚠️ 不指定 DbType 时插件会尝试自动探测数据库类型，多数据源场景下会误判。</li>
 *   <li><b>{@code maxLimit} 与 {@code overflow}</b>：
 *       {@code maxLimit} 是单页最大条数硬上限（防止 {@code size=999999} 拖垮数据库）；
 *       {@code overflow=false} 表示页码超过总页数时<b>返回空列表</b>而不是回到第一页
 *       （回到第一页会让前端「翻到最后一页后再点下一页」看到重复数据）。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Configuration
public class MybatisPlusConfig {

    /**
     * MyBatis-Plus 拦截器链。
     *
     * <p>⚠️ 注意：{@code @Bean} 方法名不影响插件顺序，
     * 顺序由 {@code addInnerInterceptor} 的调用顺序决定。</p>
     *
     * @return MyBatis-Plus 拦截器
     */
    @Bean
    public MybatisPlusInterceptor mybatisPlusInterceptor() {
        MybatisPlusInterceptor interceptor = new MybatisPlusInterceptor();

        // ---------- 1. 分页插件（必须排第一，见类注释） ----------
        PaginationInnerInterceptor paginationInterceptor = new PaginationInnerInterceptor(DbType.MYSQL);
        // 单页最大条数：超过则按此值截断，防止 size=999999 造成慢查询与 OOM
        paginationInterceptor.setMaxLimit(100L);
        // 页码溢出处理：false = 超过总页数返回空列表（避免前端看到重复的第一页数据）
        paginationInterceptor.setOverflow(false);
        // 优化 COUNT SQL：自动去掉 ORDER BY 等对计数无意义的子句，提升 COUNT 性能
        paginationInterceptor.setOptimizeJoin(true);
        interceptor.addInnerInterceptor(paginationInterceptor);

        // ---------- 2. 乐观锁插件（配合实体上的 @Version 字段） ----------
        // 生成的 SQL：UPDATE ... SET version = version + 1 WHERE id = ? AND version = ?
        // 影响行数 = 0 说明版本已被其他事务修改 → 并发冲突，由业务决定重试还是拒绝
        interceptor.addInnerInterceptor(new OptimisticLockerInnerInterceptor());

        // ---------- 3. 防全表更新/删除插件（生产安全底线） ----------
        interceptor.addInnerInterceptor(new BlockAttackInnerInterceptor());

        // ---------- 4. 关于「非法 SQL 检测」插件 ----------
        // ⚠️ MyBatis-Plus 3.5.9 已移除 IllegalSqlInnerInterceptor（原用于检测全表扫描、
        //    笛卡尔积等），如需该能力请降级到 3.5.6 以下，或改用其他 SQL 审计方案。
        //    本项目不引入：它会对每条 SQL 做语法分析，有性能开销，
        //    而「防全表更新」已由 BlockAttackInnerInterceptor 覆盖。

        log.info("[MyBatis-Plus] 插件链装配完成：分页 → 乐观锁 → 防全表更新");
        return interceptor;
    }
}
