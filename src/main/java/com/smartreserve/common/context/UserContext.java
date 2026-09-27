package com.smartreserve.common.context;

import com.smartreserve.common.exception.BizException;
import com.smartreserve.common.result.ResultCode;

/**
 * 当前登录用户上下文
 *
 * <p><b>职责</b>：在请求线程内传递「当前登录用户」信息，
 * 让 Service / Controller 无需层层透传 userId 参数。</p>
 *
 * <p><b>一、为什么必须有这个类（解决什么真实问题）</b></p>
 * <ul>
 *   <li><b>安全</b>：用户 ID 只能来自服务端签发的 JWT，
 *       <b>绝不能从请求参数接收</b> —— 否则用户可以改成别人的 ID，
 *       造成<b>水平越权</b>（用自己的身份操作他人数据）。</li>
 *   <li><b>代码整洁</b>：若不用上下文，每个方法签名都要加 {@code Long userId}，
 *       从 Controller 一路传到 Mapper，污染整个调用链。</li>
 * </ul>
 *
 * <p><b>二、⚠️ ThreadLocal 的三个经典陷阱（必须知道）</b></p>
 * <table border="1">
 *   <tr><th>陷阱</th><th>后果</th><th>本类的应对</th></tr>
 *   <tr><td><b>线程池复用导致数据污染</b></td>
 *       <td>Tomcat 线程是池化复用的。若不清理，
 *           下一个请求会读到上一个用户的 ID → <b>严重越权</b></td>
 *       <td>提供 {@link #clear()}，由拦截器在 {@code afterCompletion} 中<b>强制调用</b>；
 *           并把 ThreadLocal 声明为 {@code static final}</td></tr>
 *   <tr><td><b>不跨线程传递</b></td>
 *       <td>异步任务（{@code @Async}）、MQ 消费线程中读取会得到 null</td>
 *       <td>需显式传递：{@code @Async} 用 {@code TaskDecorator}，
 *           MQ 用消息体携带（本项目 {@code OrderIssueMessage.traceId} 同理）</td></tr>
 *   <tr><td><b>内存泄漏</b></td>
 *       <td>ThreadLocal 的 key 是弱引用、value 是强引用，
 *           线程长期存活时 value 无法回收</td>
 *       <td>{@code clear()} 会移除整个 Entry（不只是置 null），
 *           这是唯一正确的清理方式</td></tr>
 * </table>
 *
 * <p><b>三、为什么用「内部类 + 两个 ThreadLocal」而不是一个 Map</b></p>
 * <ul>
 *   <li>每个字段一个独立的 {@code ThreadLocal}，
 *       避免「一个 Map 存所有字段」带来的额外对象分配与类型转换。</li>
 *   <li>{@code static class} 保证 ThreadLocal 实例不会被外部类实例引用，
 *       减少 GC Root 链长度。</li>
 * </ul>
 *
 * <p><b>四、完整的生命周期（W1 接入 JWT 后）</b></p>
 * <pre>
 *   请求进入
 *     ↓ AuthInterceptor.preHandle()      → 解析 JWT，UserContext.set(userId, role)
 *     ↓ Controller / Service             → UserContext.requireUserId()
 *     ↓ AuthInterceptor.afterCompletion() → UserContext.clear()   ← 必须执行！
 *   请求结束
 * </pre>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li>{@code InheritableThreadLocal} 可以让子线程继承父线程的值，
 *       ⚠️ 但<b>对线程池无效</b>（线程是复用的，创建时机与任务提交时机不一致）。
 *       所以本类<b>不使用</b>它 —— 用线程池时它会带来「看起来能用、偶尔出错」
 *       的隐蔽 bug，比显式传递更危险。</li>
 *   <li>{@code requireUserId()} 与 {@code getUserId()} 的区别：
 *       前者在未登录时抛异常（适合必须登录的接口），
 *       后者返回 null（适合「登录可选」的接口，如场次详情）。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
public final class UserContext {

    private UserContext() {
        throw new UnsupportedOperationException("上下文类禁止实例化");
    }

    /**
     * 用户 ID 持有器。
     * <p>⚠️ 必须是 {@code static final}：保证全局唯一实例，
     * 且不会被外部类实例的生命周期影响。</p>
     */
    private static final ThreadLocal<Long> USER_ID_HOLDER = new ThreadLocal<>();

    /**
     * 用户角色持有器（运营端使用）。
     */
    private static final ThreadLocal<Integer> ROLE_HOLDER = new ThreadLocal<>();

    /**
     * 运营账号 ID 持有器（运营端使用，用于审计日志）。
     */
    private static final ThreadLocal<Long> OPS_USER_ID_HOLDER = new ThreadLocal<>();

    /**
     * 写入当前登录用户信息。
     *
     * @param userId 用户 ID
     * @param role   角色（C 端可传 null）
     */
    public static void set(Long userId, Integer role) {
        USER_ID_HOLDER.set(userId);
        ROLE_HOLDER.set(role);
    }

    /**
     * 写入运营账号 ID（运营端登录时调用）。
     *
     * @param opsUserId 运营账号 ID
     */
    public static void setOpsUserId(Long opsUserId) {
        OPS_USER_ID_HOLDER.set(opsUserId);
    }

    /**
     * 获取当前登录用户 ID，未登录时返回 null。
     *
     * <p>适用场景：「登录可选」的接口，如场次详情
     * （未登录也能看，登录后额外判断限购额度）。</p>
     *
     * @return 用户 ID，未登录时返回 null
     */
    public static Long getUserId() {
        return USER_ID_HOLDER.get();
    }

    /**
     * 获取当前登录用户 ID，未登录时抛异常。
     *
     * <p>适用场景：「必须登录」的接口，如抢票、取消订单。</p>
     *
     * @return 用户 ID
     * @throws BizException 未登录时抛出
     */
    public static Long requireUserId() {
        Long userId = USER_ID_HOLDER.get();
        if (userId == null) {
            throw new BizException(ResultCode.UNAUTHORIZED);
        }
        return userId;
    }

    /**
     * 获取当前登录用户角色。
     *
     * @return 角色码，未登录时返回 null
     */
    public static Integer getRole() {
        return ROLE_HOLDER.get();
    }

    /**
     * 获取当前运营账号 ID（审计日志用）。
     *
     * @return 运营账号 ID，非运营端请求时返回 null
     */
    public static Long getOpsUserId() {
        return OPS_USER_ID_HOLDER.get();
    }

    /**
     * 清理上下文。
     *
     * <p><b>⚠️ 必须在请求结束时调用</b>（由拦截器的 {@code afterCompletion} 执行）。
     * 不清理会导致「线程池复用 → 下一个请求读到上一个用户的身份」
     * 这种<b>最严重的越权漏洞</b>。</p>
     *
     * <p>⚠️ 用 {@code remove()} 而非 {@code set(null)}：
     * 后者只把 value 置空，Entry 对象仍留在 ThreadLocalMap 中；
     * 前者会移除整个 Entry，彻底避免内存泄漏。</p>
     */
    public static void clear() {
        USER_ID_HOLDER.remove();
        ROLE_HOLDER.remove();
        OPS_USER_ID_HOLDER.remove();
    }
}
