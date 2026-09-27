package com.smartreserve.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.smartreserve.entity.OpsUser;
import org.apache.ibatis.annotations.Mapper;

/**
 * 运营账号 Mapper
 *
 * <p><b>职责</b>：运营账号的持久化操作。</p>
 *
 * <p><b>⚠️ 安全提示：查询运营账号时必须显式指定返回字段</b></p>
 * <pre>{@code
 * // ❌ 危险：把 password_hash 也查出来了，一旦被日志打印或序列化就泄露
 * opsUserMapper.selectOne(Wrappers.<OpsUser>lambdaQuery().eq(OpsUser::getUsername, username));
 *
 * // ✅ 推荐：显式指定字段
 * opsUserMapper.selectOne(Wrappers.<OpsUser>lambdaQuery()
 *         .select(OpsUser::getId, OpsUser::getUsername, OpsUser::getRole, OpsUser::getStatus)
 *         .eq(OpsUser::getUsername, username));
 * }</pre>
 * <p>虽然 {@code OpsUser.passwordHash} 上标注了 {@code @JsonIgnore}
 * （防止序列化泄露），但<b>日志打印 {@code toString()} 不受该注解保护</b>。
 * 「能不查就不查」是最彻底的做法。</p>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>最小权限原则在数据层的体现</b>：只查业务真正需要的字段，
 *       既能减少网络传输与内存占用，又能降低泄露风险。</li>
 *   <li><b>{@code @JsonIgnore} 的边界</b>：它只影响 Jackson 序列化，
 *       不影响 {@code toString()}、日志、序列化到 Redis 等场景。
 *       不要把它当成「数据脱敏」的万能方案。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Mapper
public interface OpsUserMapper extends BaseMapper<OpsUser> {
}
