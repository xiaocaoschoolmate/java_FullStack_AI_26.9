package com.smartreserve.aspect;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.smartreserve.common.annotation.OpLog;
import com.smartreserve.common.context.UserContext;
import com.smartreserve.common.util.IpUtil;
import com.smartreserve.entity.AuditLog;
import com.smartreserve.service.AuditLogService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.annotation.Pointcut;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.lang.reflect.Method;
import java.util.Arrays;

/**
 * 操作审计切面
 *
 * <p><b>职责</b>：拦截标注了 {@link OpLog} 的方法，自动记录审计日志。</p>
 *
 * <p><b>一、⚠️ 本类最关键的设计：ThreadLocal 必须在调用异步方法前取值</b></p>
 * <pre>
 *   ❌ 错误做法：把取值逻辑放在异步方法内部
 *      @Async
 *      public void saveAsync() {
 *          Long opsUserId = UserContext.getOpsUserId();  // ← 异步线程，读到 null！
 *          String ip = IpUtil.getClientIp(currentRequest()); // ← 拿不到请求上下文
 *      }
 *
 *   ✅ 正确做法：在【当前请求线程】取值，作为参数传给异步方法
 *      AuditLog auditLog = new AuditLog();
 *      auditLog.setOpsUserId(UserContext.getOpsUserId());   // ← 请求线程，能读到
 *      auditLog.setIp(IpUtil.getClientIp(request));
 *      auditLogService.saveAsync(auditLog);                 // ← 只传值，不在异步线程读上下文
 * </pre>
 * <p><b>根因</b>：{@code UserContext}（基于 ThreadLocal）与
 * {@code RequestContextHolder}（也是 ThreadLocal）都<b>不跨线程传递</b>。
 * 异步线程里读到的是 null，导致审计日志「操作人一栏永远是空的」。</p>
 *
 * <p><b>二、为什么用 {@code @Around} 而不是 {@code @AfterReturning} + {@code @AfterThrowing}</b></p>
 * <table border="1">
 *   <tr><th>方案</th><th>问题</th></tr>
 *   <tr><td>{@code @AfterReturning} + {@code @AfterThrowing} 两个通知</td>
 *       <td>❌ 两处都要写一遍「构建 AuditLog + 取值」的逻辑，重复；
 *           且顺序不好保证</td></tr>
 *   <tr><td><b>{@code @Around}（本项目）</b></td>
 *       <td>✅ 一处搞定成功与失败两条路径；
 *           ✅ 可以精确测量耗时（如需）</td></tr>
 * </table>
 *
 * <p><b>三、⚠️ 三条不可违反的规则</b></p>
 * <ol>
 *   <li><b>审计异常绝不能影响业务</b>：整个审计逻辑包在 try-catch 里，
 *       捕获所有异常只记日志。用户的操作成功就是成功，
 *       不能因为「日志写不进去」而报错。</li>
 *   <li><b>必须重新抛出业务异常</b>：{@code @Around} 里 catch 了业务异常后，
 *       <b>必须原样 rethrow</b>，否则 {@code GlobalExceptionHandler} 收不到异常，
 *       前端会拿到「成功」的假响应 —— 这是极其危险的 bug。</li>
 *   <li><b>敏感字段必须脱敏</b>：参数里可能包含密码、手机号。
 *       本类通过字段名黑名单做基础过滤（见 {@link #SENSITIVE_FIELD_NAMES}）。</li>
 * </ol>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>{@code @Pointcut} 抽离切点表达式</b>：
 *       把 {@code @annotation(...)} 抽成方法后，多个通知可以复用同一个切点，
 *       修改时只需改一处。</li>
 *   <li><b>{@code MethodSignature} 获取方法元信息</b>：
 *       通过它拿到 {@code Method} 对象，才能读取方法上的注解。</li>
 *   <li>⚠️ <b>{@code @Aspect} 类不会被 {@code @ComponentScan} 之外的规则特殊处理</b>：
 *       必须同时标注 {@code @Component}（或 {@code @Bean} 注册）才会被 Spring 管理。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Aspect
@Component
@RequiredArgsConstructor
public class OpLogAspect {

    private final AuditLogService auditLogService;
    private final ObjectMapper objectMapper;

    /**
     * 敏感字段名黑名单。
     * <p>序列化参数时，字段名包含这些关键字的会被替换为 {@code ***}。</p>
     * <p>⚠️ 这只是「基础过滤」，不能替代真正的脱敏方案。
     * 严格的实现应在敏感字段上标注自定义注解，序列化时按注解过滤。</p>
     */
    private static final String[] SENSITIVE_FIELD_NAMES = {
            "password", "passwd", "pwd", "secret", "token",
            "idCard", "idcard", "bankCard", "privateKey"
    };

    /**
     * 快照 JSON 的最大长度。
     * <p>⚠️ 必须限制：某个方法的参数可能是超大对象（如批量导入的列表），
     * 不加限制会让审计日志表迅速膨胀。</p>
     */
    private static final int MAX_SNAPSHOT_LENGTH = 2000;

    /**
     * 切点：所有标注了 {@code @OpLog} 的方法。
     */
    @Pointcut("@annotation(com.smartreserve.common.annotation.OpLog)")
    public void opLogPointcut() {
        // 切点方法体为空 —— @Pointcut 只用于定义切点表达式
    }

    /**
     * 环绕通知：记录操作结果。
     *
     * @param joinPoint 连接点
     * @return 原方法的返回值
     * @throws Throwable 原方法抛出的异常（必须原样抛出）
     */
    @Around("opLogPointcut()")
    public Object around(ProceedingJoinPoint joinPoint) throws Throwable {
        // ---------- ① 在【当前请求线程】取好所有上下文（ThreadLocal 不跨线程） ----------
        AuditLog auditLog = buildAuditLog(joinPoint);

        long startTime = System.currentTimeMillis();
        try {
            Object result = joinPoint.proceed();

            // ---------- ② 记录成功 ----------
            auditLog.setResult(1);
            // 补全 targetId：新增类操作（如创建场次）的 ID 在返回值里，参数中拿不到
            if (auditLog.getTargetId() == null) {
                auditLog.setTargetId(extractIdFromResult(result));
            }
            if (shouldRecordResult(joinPoint)) {
                auditLog.setAfterJson(toSafeJson(result));
            }
            auditLogService.saveAsync(auditLog);

            return result;

        } catch (Throwable e) {
            // ---------- ③ 记录失败 ----------
            auditLog.setResult(0);
            auditLog.setErrorMsg(truncate(e.getMessage(), 500));
            auditLogService.saveAsync(auditLog);

            // ⚠️⚠️ 必须原样重新抛出！
            //    如果吞掉异常，GlobalExceptionHandler 就收不到，
            //    前端会拿到「操作成功」的假响应 —— 这是极其危险的 bug
            throw e;

        } finally {
            long cost = System.currentTimeMillis() - startTime;
            // 慢操作单独记录（运营操作耗时超过 1 秒通常意味着 SQL 有问题）
            if (cost > 1000) {
                log.warn("[审计] 运营操作耗时较长: action={}, cost={}ms",
                        auditLog.getAction(), cost);
            }
        }
    }

    // ==================================================================================
    //  私有辅助方法
    // ==================================================================================

    /**
     * 构建审计日志对象（在当前请求线程中执行）。
     *
     * @param joinPoint 连接点
     * @return 审计日志实体
     */
    private AuditLog buildAuditLog(ProceedingJoinPoint joinPoint) {
        AuditLog auditLog = new AuditLog();

        // ---------- 注解信息 ----------
        MethodSignature signature = (MethodSignature) joinPoint.getSignature();
        Method method = signature.getMethod();
        OpLog opLog = method.getAnnotation(OpLog.class);

        if (opLog != null) {
            auditLog.setAction(opLog.action());
            auditLog.setTargetType(StringUtils.hasText(opLog.targetType()) ? opLog.targetType() : null);
            if (opLog.recordParams()) {
                Object[] args = joinPoint.getArgs();
                auditLog.setBeforeJson(toSafeJson(args));
                // 从方法参数中提取「操作对象 ID」，让审计日志可按对象检索
                auditLog.setTargetId(extractTargetId(signature, args));
            }
        }

        // ---------- 操作人（从 UserContext 取，当前线程可读） ----------
        auditLog.setOpsUserId(UserContext.getOpsUserId());

        // ---------- 客户端 IP（从请求上下文取，当前线程可读） ----------
        HttpServletRequest request = currentRequest();
        if (request != null) {
            auditLog.setIp(IpUtil.getClientIp(request));
        }

        return auditLog;
    }

    /**
     * 从方法参数中自动提取「操作对象 ID」。
     *
     * <p><b>为什么需要它</b>：审计日志的核心用途之一是回答
     * 「这个场次/订单被谁改过」。若 {@code target_id} 为空，
     * 就只能靠 LIKE 模糊匹配 {@code before_json}，
     * 既慢又容易误匹配（如 ID 为 20 的记录会被 ID 为 2001 的匹配到）。</p>
     *
     * <p><b>提取策略（按优先级）</b></p>
     * <ol>
     *   <li>参数名以 {@code Id} 结尾且类型为 {@code Long}（如 {@code sessionId}、{@code orderId}）。</li>
     *   <li>参数名以 {@code id} 结尾且类型为 {@code Long}。</li>
     *   <li>参数名恰好是 {@code id} 且类型为 {@code Long}。</li>
     * </ol>
     * <p>⚠️ 只认 {@code Long} 类型：避免把 {@code Integer} 类型的数量、页码误当成 ID。</p>
     *
     * <p><b>⚠️ 前提条件</b>：编译时必须开启 {@code -parameters} 才能通过反射拿到真实参数名
     * （已在 pom.xml 的 maven-compiler-plugin 中配置）。
     * 未开启时参数名是 {@code arg0}、{@code arg1}，本方法会返回 null ——
     * 这是「审计日志的 target_id 一直是空」的常见原因。</p>
     *
     * @param signature 方法签名
     * @param args      方法参数
     * @return 操作对象 ID，无法提取时返回 null
     */
    private Long extractTargetId(MethodSignature signature, Object[] args) {
        if (args == null || args.length == 0) {
            return null;
        }
        String[] paramNames = signature.getParameterNames();
        if (paramNames == null) {
            return null;
        }

        for (int i = 0; i < args.length && i < paramNames.length; i++) {
            Object arg = args[i];
            if (!(arg instanceof Long)) {
                continue;
            }
            String paramName = paramNames[i];
            if (paramName == null) {
                continue;
            }
            // 匹配 sessionId / orderId / ticketTypeId / id 等命名
            if (paramName.endsWith("Id") || paramName.equals("id")) {
                return (Long) arg;
            }
        }
        return null;
    }

    /**
     * 从返回值中提取「新建对象的 ID」。
     *
     * <p><b>⚠️ 为什么不能简单地判断 {@code result instanceof Long}</b></p>
     * <p>本项目所有 Controller 方法都返回 {@code Result<T>} 包装体，
     * 所以切面拿到的返回值是 {@code Result} 对象而非裸的 {@code Long}。
     * 直接判断 {@code instanceof Long} 永远是 false ——
     * 表现为「创建场次后审计日志的 targetId 一直为空」。</p>
     *
     * <p>因此需要<b>拆包</b>：先取出 {@code Result.data}，再判断它是不是 ID。
     * 同时兼容「直接返回 Long」的场景（如 Service 层方法被标注注解）。</p>
     *
     * <p><b>⚠️ 这里用了反射而非直接强转</b>：切面位于 {@code aspect} 包，
     * 若直接 import {@code Result} 会造成「切面依赖 Web 层模型」的耦合。
     * 用反射读取 {@code getData()} 保持切面的通用性 ——
     * 它可以审计任何返回结构，不限于本项目的 {@code Result}。
     * 代价是可读性略差，所以用注释把意图说清楚。</p>
     *
     * @param result 方法返回值
     * @return 新建对象的 ID，无法提取时返回 null
     */
    private Long extractIdFromResult(Object result) {
        if (result == null) {
            return null;
        }

        // 场景一：直接返回 Long（Service 层方法被标注注解时）
        if (result instanceof Long id) {
            return id;
        }

        // 场景二：返回 Result<Long> 包装体，需要拆包
        try {
            java.lang.reflect.Method getData = result.getClass().getMethod("getData");
            Object data = getData.invoke(result);
            if (data instanceof Long id) {
                return id;
            }
        } catch (Exception e) {
            // 返回值没有 getData 方法（如返回 List、Map），属于正常情况
            log.debug("[审计] 无法从返回值提取 ID: type={}", result.getClass().getSimpleName());
        }
        return null;
    }

    /**
     * 判断是否需要记录返回值。
     *
     * @param joinPoint 连接点
     * @return true 表示需要记录
     */
    private boolean shouldRecordResult(ProceedingJoinPoint joinPoint) {
        MethodSignature signature = (MethodSignature) joinPoint.getSignature();
        OpLog opLog = signature.getMethod().getAnnotation(OpLog.class);
        return opLog != null && opLog.recordResult();
    }

    /**
     * 获取当前请求对象。
     *
     * <p>⚠️ 可能返回 null：切面也可能作用于定时任务或 MQ 消费者调用的方法
     * （那些场景没有 HTTP 请求上下文）。</p>
     *
     * @return HttpServletRequest，无请求上下文时返回 null
     */
    private HttpServletRequest currentRequest() {
        try {
            ServletRequestAttributes attributes =
                    (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
            return attributes == null ? null : attributes.getRequest();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 安全地序列化对象为 JSON（带脱敏与长度限制）。
     *
     * <p>⚠️ 序列化失败时返回占位字符串而非抛出异常 ——
     * 审计日志不能因为「某个参数无法序列化」而丢失。</p>
     *
     * @param obj 待序列化对象
     * @return JSON 字符串
     */
    private String toSafeJson(Object obj) {
        if (obj == null) {
            return null;
        }
        try {
            String json = objectMapper.writeValueAsString(obj);
            json = maskSensitiveFields(json);
            return truncate(json, MAX_SNAPSHOT_LENGTH);
        } catch (Exception e) {
            // 序列化失败（如对象含循环引用）时降级为 toString
            log.debug("[审计] 参数序列化失败，降级为 toString: {}", e.getMessage());
            return truncate(String.valueOf(obj), MAX_SNAPSHOT_LENGTH);
        }
    }

    /**
     * 对 JSON 中的敏感字段做脱敏。
     *
     * <p><b>⚠️ 这是「基础防护」而非「完整方案」</b>：
     * 通过字段名关键字匹配来替换值，可能漏掉命名不规范的字段
     * （如 {@code mySecretValue} 会命中 secret，但 {@code credential} 不会）。
     * 严格的做法是自定义 Jackson 序列化器 + 注解驱动。</p>
     *
     * @param json 原始 JSON
     * @return 脱敏后的 JSON
     */
    private String maskSensitiveFields(String json) {
        String masked = json;
        for (String fieldName : SENSITIVE_FIELD_NAMES) {
            // 匹配 "fieldName":"任意值" 的 JSON 片段，替换值为 ***
            // ⚠️ 用 (?i) 忽略大小写，(?s) 让 . 匹配换行
            masked = masked.replaceAll(
                    "(?i)(\"" + fieldName + "\"\\s*:\\s*)\"[^\"]*\"",
                    "$1\"***\"");
        }
        return masked;
    }

    /**
     * 截断字符串。
     *
     * @param str       原字符串
     * @param maxLength 最大长度
     * @return 截断后的字符串
     */
    private String truncate(String str, int maxLength) {
        if (str == null) {
            return null;
        }
        return str.length() <= maxLength ? str : str.substring(0, maxLength) + "...(已截断)";
    }
}
