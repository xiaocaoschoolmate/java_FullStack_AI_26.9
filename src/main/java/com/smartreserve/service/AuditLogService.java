package com.smartreserve.service;

import com.smartreserve.entity.AuditLog;

/**
 * 操作审计服务接口
 *
 * <p><b>职责</b>：异步落库审计日志，保证「审计失败不影响业务」。</p>
 *
 * <p><b>一、⚠️ 为什么必须异步（本接口存在的核心理由）</b></p>
 * <table border="1">
 *   <tr><th>方案</th><th>问题</th></tr>
 *   <tr><td>在业务事务内同步写审计日志</td>
 *       <td>❌ 审计写失败会导致<b>业务回滚</b> ——
 *           用户明明下架成功了，却因为「日志表满了」而报错，体验极差</td></tr>
 *   <tr><td>在业务事务外同步写</td>
 *       <td>⚠️ 业务成功但审计失败时，会出现「操作发生了但没有记录」的审计盲区</td></tr>
 *   <tr><td><b>异步写 + 失败降级到本地文件（本项目）</b></td>
 *       <td>✅ 业务不受影响；✅ 即使 DB 不可用，日志仍能在文件里找到</td></tr>
 * </table>
 *
 * <p><b>二、⚠️ 异步带来的两个必须处理的问题</b></p>
 * <ol>
 *   <li><b>ThreadLocal 丢失</b>：{@code UserContext} 和 {@code MDC} 都是 ThreadLocal，
 *       不会跨线程传递。所以切面必须在<b>调用异步方法之前</b>就把
 *       opsUserId、IP、traceId 等上下文信息<b>取出并作为参数传入</b>，
 *       而不是在异步方法内部去读。</li>
 *   <li><b>线程池队列满</b>：审计日志的写入频率与运营操作频率一致（很低），
 *       所以用默认的 {@code taskExecutor} 即可。
 *       ⚠️ 但必须接受「队列满时日志可能丢失」这个事实 ——
 *       这是异步化的固有代价，所以生产环境应同时保留本地文件日志作为兜底。</li>
 * </ol>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>{@code @Async} 失效的三个经典原因</b>：
 *       ① 同类内部方法调用（绕过代理）；
 *       ② 方法非 {@code public}；
 *       ③ 返回类型不是 {@code void} 或 {@code Future}。
 *       ⚠️ 这就是为什么审计写入必须放在<b>独立的 Service 类</b>中 ——
 *       若放在切面类里自己调自己，{@code @Async} 不会生效。</li>
 *   <li><b>异步方法的异常处理</b>：{@code @Async} 方法抛出的异常不会传播到调用方，
 *       必须通过 {@code AsyncUncaughtExceptionHandler} 捕获
 *       （已在 {@code AsyncConfig} 中配置）。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
public interface AuditLogService {

    /**
     * 异步保存审计日志。
     *
     * <p>⚠️ <b>调用方必须在调用前把所有上下文信息塞进 {@code auditLog} 对象</b>，
     * 因为异步线程读不到调用线程的 ThreadLocal。</p>
     *
     * @param auditLog 审计日志实体（opsUserId / action / ip 等字段需已填好）
     */
    void saveAsync(AuditLog auditLog);

    /**
     * 同步保存审计日志（用于「必须确保记录成功」的场景，如资金相关操作）。
     *
     * <p>⚠️ 与 {@link #saveAsync} 的区别：本方法会阻塞调用线程。
     * 仅在「审计失败必须让业务也失败」的极少数场景使用
     * （如人工修正库存、强制退款）。</p>
     *
     * @param auditLog 审计日志实体
     */
    void saveSync(AuditLog auditLog);
}
