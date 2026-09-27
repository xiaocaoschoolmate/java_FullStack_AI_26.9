package com.smartreserve.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.smartreserve.entity.User;
import org.apache.ibatis.annotations.Mapper;

/**
 * C端用户 Mapper
 *
 * <p><b>职责</b>：用户表的持久化操作。</p>
 *
 * <p><b>为什么这个 Mapper 不需要自定义方法</b>：用户表的查询都很简单
 * （按手机号查、按 ID 查、按状态筛选），MyBatis-Plus 的
 * {@code BaseMapper} + {@code LambdaQueryWrapper} 已经足够：</p>
 * <pre>{@code
 * // 按手机号查用户（登录用）
 * User user = userMapper.selectOne(
 *     Wrappers.<User>lambdaQuery().eq(User::getMobile, mobile));
 *
 * // 分页查用户列表（运营后台）
 * Page<User> page = userMapper.selectPage(
 *     new Page<>(current, size),
 *     Wrappers.<User>lambdaQuery()
 *         .eq(status != null, User::getStatus, status)
 *         .orderByDesc(User::getCreateTime));
 * }</pre>
 *
 * <p><b>⚠️ 什么时候才需要自定义方法</b>：
 * ① 多表 join（{@code BaseMapper} 只支持单表）；
 * ② 复杂聚合（GROUP BY / HAVING）；
 * ③ 需要精确控制 SQL（如本项目的库存扣减、状态机 CAS）。</p>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>{@code LambdaQueryWrapper} 优于 {@code QueryWrapper}</b>：
 *       前者用方法引用 {@code User::getMobile} 而非字符串 {@code "mobile"}，
 *       <b>字段改名时编译期就会报错</b>，而字符串写错只能等到运行时才发现。
 *       这是类型安全带来的巨大收益。</li>
 *   <li><b>条件构造器的「条件开关」重载</b>：
 *       {@code .eq(status != null, User::getStatus, status)}
 *       —— 第一个参数为 false 时该条件不拼进 SQL。
 *       这比 {@code if (status != null) { wrapper.eq(...) }} 简洁得多，
 *       是 MyBatis-Plus 最实用的特性之一。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Mapper
public interface UserMapper extends BaseMapper<User> {
}
