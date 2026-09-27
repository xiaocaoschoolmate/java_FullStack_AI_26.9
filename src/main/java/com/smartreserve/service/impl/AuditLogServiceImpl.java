package com.smartreserve.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.smartreserve.entity.AuditLog;
import com.smartreserve.entity.OpsUser;
import com.smartreserve.mapper.AuditLogMapper;
import com.smartreserve.mapper.OpsUserMapper;
import com.smartreserve.service.AuditLogService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * 操作审计服务实现
 *
 * <p><b>职责</b>：把审计日志写入数据库，失败时降级到本地日志文件。</p>
 *
 * <p><b>一、⚠️ 为什么用独立的 Service 类而不是把 {@code @Async} 写在切面里</b></p>
 * <pre>
 *   ❌ 错误做法：在切面类中定义 @Async 方法并自己调用
 *      public class OpLogAspect {
 *          public void doAround() {
 *              saveAsync(log);   // ← 同类内部调用，绕过 Spring 代理，@Async 失效！
 *          }
 *          @Async
 *          public void saveAsync(AuditLog log) { ... }
 *      }
 *      → 方法会【同步执行】，异步化完全没生效，而且没有任何报错，极难发现
 *
 *   ✅ 正确做法：抽到独立的 Service 类
 *      aspect → auditLogService.saveAsync(log)   // ← 跨类调用，走代理，@Async 生效
 * </pre>
 * <p><b>根因</b>：{@code @Async} 依赖 Spring AOP 代理。同类内部调用不经过代理对象，
 * 因此注解被完全忽略。<b>这是 Spring AOP 最经典的失效场景</b>，
 * {@code @Transactional} 也是同理。</p>
 *
 * <p><b>二、⚠️ 失败降级策略（本类最重要的设计）</b></p>
 * <ol>
 *   <li><b>正常路径</b>：写入 {@code t_audit_log} 表。</li>
 *   <li><b>DB 不可用</b>：捕获异常，把审计内容以 ERROR 级别打进日志文件。
 *       虽然不如结构化查询方便，但至少「证据没丢」，
 *       且 ERROR 日志会触发告警，运维能及时介入。</li>
 *   <li>⚠️ <b>绝不能因为审计失败而抛出异常</b>：
 *       本方法是异步执行的，抛异常会被 {@code AsyncUncaughtExceptionHandler} 捕获并记日志，
 *       但因为已经脱离业务事务，不会影响业务。这是异步化带来的天然隔离。</li>
 * </ol>
 *
 * <p><b>三、⚠️ 关于 {@code opsUserName} 的查询</b></p>
 * <ul>
 *   <li>审计日志需要「人名」才能被人类读懂，但 JWT 里只带了 ID。</li>
 *   <li>方案对比：
 *       <br>① 把姓名塞进 JWT → 免查询，但员工姓名会暴露在 token 中（token 是 Base64 编码，可解码）；
 *       <br>② 在异步方法里查一次 OpsUser 表（本项目）→ 多一次查询，但异步执行、频率极低，可接受；
 *       <br>③ 完全冗余在切面里传 → 需要切面层查表，增加请求线程负担。</li>
 *   <li><b>结论</b>：选方案 ②。理由是「审计写入是低频异步操作，
 *       一次额外查询的成本远低于把员工姓名放进 token 的安全代价」。</li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li>{@code @Async} 方法必须是 {@code public} 且返回 {@code void} 或 {@code Future}
 *       （返回 void 时异常只能靠 {@code AsyncUncaughtExceptionHandler} 兜底）。</li>
 *   <li><b>异步 + 事务</b>：{@code @Async} 方法与调用方<b>不在同一个事务</b>中，
 *       它会开启自己的新事务（或没有事务）。
 *       这正是我们想要的 —— 审计日志独立提交，不受业务回滚影响。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AuditLogServiceImpl implements AuditLogService {

    // 【这两个字段在干嘛】Spring 构造器注入的两个依赖：
    //   ① auditLogMapper —— 往 t_audit_log 表写审计记录（主职责）；
    //   ② opsUserMapper —— 查「操作人姓名」用。JWT 里只带了 opsUserId，但审计日志是给人看的，只存 ID 等于没法读，所以要补名字。
    //   为什么不把姓名直接塞进 JWT：token 是 Base64 编码、可被解码，员工姓名属于不该暴露在客户端的信息。
    private final AuditLogMapper auditLogMapper;
    private final OpsUserMapper opsUserMapper;

    /**
     * 异步保存审计日志。
     *
     * @param auditLog 审计日志实体
     */
    @Override
    @Async
    // 【这个方法在干嘛】异步保存审计日志 —— 调用方（OpLogAspect 切面）不用等落库就能返回，不拖慢业务请求。
    //   ① @Async 为什么生效：它靠 Spring AOP 代理实现，而本方法是「被别的类（切面）调用」的，走了代理；
    //      如果写在切面类里自己调自己（this.saveAsync()），就会绕过代理、异步完全失效且不报错 —— 这正是本类独立存在的原因。
    //   ② 为什么返回 void：审计是纯旁路，调用方不关心结果；代价是异常不会传播给调用方，只能靠日志兜底（见下面 doSave 的降级）。
    public void saveAsync(AuditLog auditLog) {
        doSave(auditLog);
    }

    /**
     * 同步保存审计日志。
     *
     * @param auditLog 审计日志实体
     */
    @Override
    public void saveSync(AuditLog auditLog) {
        doSave(auditLog);
    }

    /**
     * 实际的保存逻辑（同步/异步共用）。
     *
     * @param auditLog 审计日志实体
     */
    private void doSave(AuditLog auditLog) {
        // 【这个 if 在干嘛】防御性判空：拿到 null 直接返回，避免后面 auditLog.getXxx() 抛空指针。
        //   为什么放在最前面：这是整个方法唯一的「入参校验」，越早失败越省事，也不会白跑一次数据库查询。
        if (auditLog == null) {
            return;
        }

        // ---------- 补充操作人姓名（JWT 里只有 ID） ----------
        // 【这行代码在干嘛】先把「操作人姓名」补齐，再写库。
        //   ① 做什么：拿 opsUserId 去 t_ops_user 查一次，把姓名冗余写进审计记录。
        //   ② 为什么冗余而不做关联查询：审计日志要长期保留，如果以后运营账号被删除，join 就查不到名字了；
        //      冗余一份「当时的姓名」，日志永远可读。
        //   ③ 为什么可以接受这次额外查询：审计写入是低频异步操作，一次查询的成本远低于把姓名放进 token 的安全代价。
        fillOperatorName(auditLog);

        try {
            // 【这行代码在干嘛】把审计记录真正写进 t_audit_log 表。
            //   ① 为什么它被 try 包住：审计失败绝不能影响业务（下一条 catch 就是降级逻辑）。
            //   ② 这一刻的事务语义：本方法由 @Async 执行、脱离业务事务，所以审计独立提交，
            //      业务回滚不会把审计记录一起回滚掉 —— 这正是我们要的「业务失败也要留下操作痕迹」。
            auditLogMapper.insert(auditLog);
            log.debug("[审计] 已记录: opsUserId={}, action={}, targetType={}, targetId={}, result={}",
                    auditLog.getOpsUserId(), auditLog.getAction(),
                    auditLog.getTargetType(), auditLog.getTargetId(), auditLog.getResult());
        } catch (Exception e) {
            // ⚠️ 降级：DB 写失败时把审计内容打进日志文件。
            //    虽然不便查询，但至少「证据没丢」，且 ERROR 级别会触发告警。
            //    ⚠️ 注意：绝不重新抛出异常 —— 审计失败不应该影响业务。
            // 【这段 catch 在干嘛】DB 写入失败时的降级：把整条审计内容以 ERROR 级别打进日志文件。
            //   ① 为什么降级而不是直接放弃：数据库可能临时不可用，但「谁在什么时候改了什么」这个证据不能丢，
            //      写进日志至少留下痕迹，而且 ERROR 级别会触发告警，运维能及时介入。
            //   ② 为什么把异常 e 作为最后一个参数：这样日志里会带上完整堆栈，能直接看出是连接池满、表锁还是别的。
            //   ③ 【最关键】catch 之后绝不 throw：审计是旁路能力，让它失败去影响业务是本末倒置。
            log.error("[审计降级] 审计日志写库失败，已降级到日志文件。"
                            + "opsUserId={}, opsUserName={}, action={}, targetType={}, targetId={}, "
                            + "result={}, ip={}, beforeJson={}, afterJson={}",
                    auditLog.getOpsUserId(), auditLog.getOpsUserName(), auditLog.getAction(),
                    auditLog.getTargetType(), auditLog.getTargetId(), auditLog.getResult(),
                    auditLog.getIp(), auditLog.getBeforeJson(), auditLog.getAfterJson(), e);
            //              ② 把异常 e 作为最后一个参数传入 → 日志里会带上完整堆栈，便于定位是连接池满还是表锁；
            //              ③ 【关键】catch 之后没有 throw —— 审计是旁路能力，绝不能因为它失败让业务回滚
        }
    }

    /**
     * 补充操作人姓名。
     *
     * <p>查询失败时不中断流程（姓名只是「可读性优化」，不是必需信息）。</p>
     *
     * @param auditLog 审计日志实体
     */
    private void fillOperatorName(AuditLog auditLog) {
        // 【这个 if 在干嘛】两种情况下直接返回、不用查库：
        //   ① opsUserId 为 null —— 都不知道是谁操作的，查也没用；
        //   ② opsUserName 已经有值 —— 调用方已经填好了，跳过查询（等于一层「已填充则跳过」的幂等判断，避免重复查库）。
        if (auditLog.getOpsUserId() == null || StringUtils.hasText(auditLog.getOpsUserName())) {
            return;
        }
        //   ① opsUserId 为 null（不知道是谁操作的，查也没用）；
        //   ② opsUserName 已经有值了（调用方已经填好，避免重复查询 —— 相当于一层「已填充则跳过」的幂等判断）
        try {
            // 【这段在干嘛】用「条件构造器」而不是写 SQL 来查操作人：
            //   ① .select(...) 只取 id / username / real_name 三列 —— 尤其不查密码哈希，避免敏感字段进入内存和日志；
            //   ② .eq(...) 就是 WHERE id = ?，而且字段用方法引用（OpsUser::getId）而不是字符串，改字段名会编译报错，比写字符串安全。
            OpsUser opsUser = opsUserMapper.selectOne(
                    Wrappers.<OpsUser>lambdaQuery()
                            // ⚠️ 只查需要的字段：避免把 password_hash 查出来
                            .select(OpsUser::getId, OpsUser::getUsername, OpsUser::getRealName)
                            .eq(OpsUser::getId, auditLog.getOpsUserId()));
            //   .select(...) 只查 id/username/real_name 三列 —— 尤其不查密码哈希，避免敏感字段被带进内存和日志
            //   .eq(...) 就是 WHERE id = ?，字段用方法引用（OpsUser::getId）而不是字符串，改字段名会编译报错
            if (opsUser != null) {
                // 优先用真实姓名，没有则退回用户名
                String name = StringUtils.hasText(opsUser.getRealName())
                        ? opsUser.getRealName() : opsUser.getUsername();
                // 【这行代码在干嘛】把查到的姓名回填到审计记录上（优先真实姓名，没有则退回用户名）。
                //   为什么不在这行再判空：上面已经用 StringUtils.hasText 判断过了，这里只负责赋值，逻辑保持单一。
                auditLog.setOpsUserName(name);
            }
        } catch (Exception e) {
            // 姓名只是可读性优化，查询失败不影响审计记录本身
            // 【这段 catch 在干嘛】查姓名失败时只记 WARN，不抛异常、也不影响审计记录本身。
            //   ① 为什么用 WARN 而不是 ERROR：查不到名字只是「日志不够好读」，不是故障，不该触发告警；
            //   ② 为什么不抛异常：审计记录本身（谁、何时、改了什么）才是重点，缺个姓名不该让整条记录写不进去。
            log.warn("[审计] 查询操作人姓名失败: opsUserId={}", auditLog.getOpsUserId(), e);
            //              不该升级成告警，更不该让审计记录写不进去
        }
    }
}
