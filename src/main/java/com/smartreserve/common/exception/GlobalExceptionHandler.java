package com.smartreserve.common.exception;

import com.smartreserve.common.result.Result;
import com.smartreserve.common.result.ResultCode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.BindException;
import org.springframework.validation.FieldError;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.stream.Collectors;

/**
 * 全局异常处理器
 *
 * <p><b>职责</b>：拦截所有从 Controller 抛出的异常，统一转换为 {@link Result} 结构，
 * 并按异常类型决定日志级别与对外文案。</p>
 *
 * <p><b>核心设计决策一：为什么用 {@code @RestControllerAdvice} 而不是在每个 Controller 写 try-catch</b></p>
 * <ul>
 *   <li>Controller 里若充斥 try-catch，业务代码会被淹没，可读性极差。</li>
 *   <li>集中处理意味着「异常 → 响应」的映射规则只有一处，改一处全局生效。</li>
 *   <li>{@code @RestControllerAdvice} = {@code @ControllerAdvice} + {@code @ResponseBody}，
 *       返回的对象会被 Jackson 自动序列化为 JSON。</li>
 * </ul>
 *
 * <p><b>核心设计决策二：日志分级（这是最容易被忽视、也最能体现功底的一点）</b></p>
 * <table border="1">
 *   <tr><th>异常类型</th><th>日志级别</th><th>是否打堆栈</th><th>理由</th></tr>
 *   <tr><td>BizException（业务异常）</td><td>WARN</td><td>❌ 不打</td>
 *       <td>属于「预期内的失败」（库存不足/限购超限）。高并发下每秒可能上万次，
 *           打堆栈会让日志文件瞬间膨胀并拖慢磁盘 IO。只记 code + message 即可定位。</td></tr>
 *   <tr><td>参数校验失败</td><td>WARN</td><td>❌ 不打</td>
 *       <td>通常是前端传参问题，不是服务端 bug。打堆栈毫无价值。</td></tr>
 *   <tr><td>系统异常（未预期）</td><td>ERROR</td><td>✅ 打</td>
 *       <td>这是真正的 bug，必须保留完整堆栈用于定位。同时应接入告警。</td></tr>
 * </table>
 *
 * <p><b>核心设计决策三：对外文案与对内日志分离</b></p>
 * <ul>
 *   <li><b>对外</b>：只返回「用户能看懂且不泄露实现」的文案。
 *       例如返回「系统繁忙，请稍后重试」，而不是「Connection refused: redis:6379」。</li>
 *   <li><b>对内</b>：日志里记录完整异常信息（含堆栈、请求路径、参数），便于排查。</li>
 *   <li>理由：异常信息常包含表名、字段名、内网 IP、SQL 片段，直接返回给前端属于信息泄露。</li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li>{@code @ExceptionHandler} 的匹配优先级：越具体的异常类型优先匹配。
 *       Spring 会按「异常继承树的深度」排序，所以 {@code BizException} 一定先于 {@code Exception} 命中。</li>
 *   <li>{@code MethodArgumentNotValidException} 是 {@code @RequestBody + @Valid} 校验失败时抛出的；
 *       {@code BindException} 是表单/查询参数绑定校验失败时抛出的。
 *       ⚠️ 注意 {@code MethodArgumentNotValidException} 在 Spring 6 中已继承 {@code BindException}，
 *       所以两者可以合并处理，但分开写更利于阅读。</li>
 *   <li>{@code ConstraintViolationException} 是方法参数上的 {@code @Validated} + 约束注解
 *       （如 {@code @Min}）校验失败时抛出的，属于「方法级校验」，与「对象级校验」不同。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    /**
     * 处理业务异常 —— 最高频的异常分支。
     *
     * <p>业务异常是「设计内的失败」，不需要堆栈，只需错误码与文案。</p>
     *
     * @param ex      业务异常
     * @param request 当前请求（用于日志记录接口路径）
     * @return 统一响应结果
     */
    @ExceptionHandler(BizException.class)
    public Result<Void> handleBizException(BizException ex, HttpServletRequest request) {
        // WARN 级别 + 不打堆栈：高并发下业务异常是常态，打堆栈会拖垮日志系统
        log.warn("[业务异常] uri={}, code={}, message={}",
                request.getRequestURI(), ex.getCode(), ex.getMessage());
        return Result.fail(ex.getCode(), ex.getMessage());
    }

    /**
     * 处理 {@code @RequestBody} 对象参数校验失败。
     *
     * <p>例：{@code @Valid @RequestBody ReservationSubmitDTO dto} 中某个字段违反 {@code @NotNull}。</p>
     *
     * @param ex 校验异常
     * @return 统一响应结果
     */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public Result<Void> handleMethodArgumentNotValid(MethodArgumentNotValidException ex) {
        // 收集所有字段的错误信息，形如 "quantity: 预约数量必须在 1~2 之间; sessionId: 场次ID不能为空"
        String detail = ex.getBindingResult().getFieldErrors().stream()
                .map(this::formatFieldError)
                .collect(Collectors.joining("; "));
        log.warn("[参数校验失败] {}", detail);
        // 对外只返回校验明细，不返回异常类名等技术信息
        return Result.fail(ResultCode.BAD_REQUEST, detail.isEmpty()
                ? ResultCode.BAD_REQUEST.getMessage() : detail);
    }

    /**
     * 处理表单 / 查询参数绑定校验失败。
     *
     * <p>例：{@code @Valid SessionQueryDTO query}（非 @RequestBody）校验失败。</p>
     *
     * @param ex 绑定异常
     * @return 统一响应结果
     */
    @ExceptionHandler(BindException.class)
    public Result<Void> handleBindException(BindException ex) {
        String detail = ex.getBindingResult().getFieldErrors().stream()
                .map(this::formatFieldError)
                .collect(Collectors.joining("; "));
        log.warn("[参数绑定失败] {}", detail);
        return Result.fail(ResultCode.BAD_REQUEST, detail.isEmpty()
                ? ResultCode.BAD_REQUEST.getMessage() : detail);
    }

    /**
     * 处理方法级参数校验失败。
     *
     * <p>例：Controller 上标 {@code @Validated}，方法参数写 {@code @Min(1) @Max(100) Integer size}。</p>
     *
     * @param ex 约束违反异常
     * @return 统一响应结果
     */
    @ExceptionHandler(ConstraintViolationException.class)
    public Result<Void> handleConstraintViolation(ConstraintViolationException ex) {
        String detail = ex.getConstraintViolations().stream()
                .map(this::formatViolation)
                .collect(Collectors.joining("; "));
        log.warn("[参数约束校验失败] {}", detail);
        return Result.fail(ResultCode.BAD_REQUEST, detail.isEmpty()
                ? ResultCode.BAD_REQUEST.getMessage() : detail);
    }

    /**
     * 处理缺少必填请求参数。
     *
     * @param ex 异常
     * @return 统一响应结果
     */
    @ExceptionHandler(MissingServletRequestParameterException.class)
    public Result<Void> handleMissingParameter(MissingServletRequestParameterException ex) {
        String message = "缺少必填参数: " + ex.getParameterName();
        log.warn("[缺少参数] {}", message);
        return Result.fail(ResultCode.BAD_REQUEST, message);
    }

    /**
     * 处理参数类型不匹配。
     *
     * <p>例：{@code /api/session/detail/abc} 但方法签名是 {@code Long id}。</p>
     *
     * @param ex 异常
     * @return 统一响应结果
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public Result<Void> handleTypeMismatch(MethodArgumentTypeMismatchException ex) {
        String message = String.format("参数 %s 类型不正确", ex.getName());
        log.warn("[参数类型不匹配] {}", message);
        return Result.fail(ResultCode.BAD_REQUEST, message);
    }

    /**
     * 处理请求体解析失败（JSON 格式错误、字段类型不匹配等）。
     *
     * <p>⚠️ 安全考虑：不能把 {@code ex.getMessage()} 直接返回，
     * 它会暴露实体类的字段名与包路径（Jackson 的报错信息非常详细）。</p>
     *
     * @param ex 异常
     * @return 统一响应结果
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public Result<Void> handleMessageNotReadable(HttpMessageNotReadableException ex) {
        // 内部日志记完整信息
        log.warn("[请求体解析失败] {}", ex.getMessage());
        // 对外只给通用提示
        return Result.fail(ResultCode.BAD_REQUEST, "请求体格式错误，请检查 JSON 结构");
    }

    /**
     * 处理请求方法不支持。
     *
     * @param ex 异常
     * @return 统一响应结果
     */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public Result<Void> handleMethodNotSupported(HttpRequestMethodNotSupportedException ex) {
        String message = String.format("不支持 %s 请求方法，支持的方法为 %s",
                ex.getMethod(), ex.getSupportedHttpMethods());
        log.warn("[请求方法不支持] {}", message);
        return Result.fail(ResultCode.METHOD_NOT_ALLOWED, message);
    }

    /**
     * 处理上传文件超过大小限制。
     *
     * <p>⚠️ 知识点：该异常在进入 Controller 之前就由 {@code MultipartResolver} 抛出，
     * 所以必须在全局处理器里捕获，否则用户看到的是 Tomcat 的默认错误页。</p>
     *
     * @param ex 异常
     * @return 统一响应结果
     */
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public Result<Void> handleMaxUploadSize(MaxUploadSizeExceededException ex) {
        log.warn("[上传文件过大] {}", ex.getMessage());
        return Result.fail(ResultCode.PAYLOAD_TOO_LARGE, "上传文件过大，单文件最大 50MB");
    }

    /**
     * 处理 404 —— 找不到处理器。
     *
     * <p>⚠️ 前置条件：{@code spring.mvc.throw-exception-if-no-handler-found=true}
     * 且 {@code spring.web.resources.add-mappings=false}，
     * 否则 Spring 会先交给静态资源处理器，返回默认的 404 页面而非本处理器的 JSON。</p>
     *
     * @param ex 异常
     * @return 统一响应结果
     */
    @ExceptionHandler(NoHandlerFoundException.class)
    public Result<Void> handleNoHandlerFound(NoHandlerFoundException ex) {
        log.warn("[接口不存在] {} {}", ex.getHttpMethod(), ex.getRequestURL());
        return Result.fail(ResultCode.NOT_FOUND, "请求的接口不存在: " + ex.getRequestURL());
    }

    /**
     * 处理 404 —— Spring 6.1 新增的静态资源未找到异常。
     *
     * <p>⚠️ 知识点：Spring Framework 6.1（Boot 3.2+）新增 {@code NoResourceFoundException}，
     * 它继承自 {@code ServletException} 而非 {@code NoHandlerFoundException}，
     * 若不单独捕获会落到兜底分支并被记为 ERROR 级别，产生大量无意义的错误告警。</p>
     *
     * @param ex 异常
     * @return 统一响应结果
     */
    @ExceptionHandler(NoResourceFoundException.class)
    public Result<Void> handleNoResourceFound(NoResourceFoundException ex) {
        log.warn("[资源不存在] {}", ex.getResourcePath());
        return Result.fail(ResultCode.NOT_FOUND);
    }

    /**
     * 处理数据库唯一键冲突。
     *
     * <p><b>为什么这个处理器对高并发项目至关重要</b>：
     * 本项目把「唯一索引」作为防重复的最后一道防线（如
     * {@code t_payment_record.uk_out_trade_no}、{@code t_idempotent_record.uk_biz_type_key}）。
     * 这意味着「唯一键冲突」是<b>预期内的正常分支</b>，而不是 bug ——
     * 它恰恰说明幂等机制生效了。</p>
     *
     * <p>因此这里返回「请勿重复提交」而不是「系统异常」，
     * 否则并发场景下用户会看到大量 500 错误。</p>
     *
     * @param ex 异常
     * @return 统一响应结果
     */
    @ExceptionHandler(DuplicateKeyException.class)
    public Result<Void> handleDuplicateKey(DuplicateKeyException ex) {
        // 注意：这里只记 warn，因为唯一键冲突在幂等设计下是正常分支
        log.warn("[唯一键冲突] 可能为重复提交，{}", ex.getMessage());
        return Result.fail(ResultCode.ORDER_DUPLICATE_SUBMIT);
    }

    /**
     * 处理 Redis 连接异常。
     *
     * <p>⚠️ 对高并发预约系统而言，Redis 是「前置依赖」：
     * Redis 不可用意味着预扣能力丧失，此时<b>必须快速失败</b>，
     * 绝不能降级为「直接查库扣减」——那会在流量洪峰下打垮数据库。</p>
     *
     * @param ex 异常
     * @return 统一响应结果
     */
    @ExceptionHandler(RedisConnectionFailureException.class)
    public Result<Void> handleRedisConnectionFailure(RedisConnectionFailureException ex) {
        log.error("[Redis 连接异常] 已触发快速失败保护", ex);
        return Result.fail(ResultCode.SERVICE_UNAVAILABLE, "系统繁忙，请稍后重试");
    }

    /**
     * 兜底处理器 —— 捕获所有未被上面分支命中的异常。
     *
     * <p><b>设计要点</b>：</p>
     * <ol>
     *   <li>必须放在最后，Spring 按异常类型的具体程度匹配，兜底分支只会在无更具体匹配时生效。</li>
     *   <li>必须打 ERROR 级别 + 完整堆栈，这是发现真实 bug 的唯一途径。</li>
     *   <li>对外必须返回<b>模糊文案</b>，绝不能把 {@code ex.getMessage()} 透出，
     *       否则会泄露 SQL、表名、内网 IP 等敏感信息。</li>
     * </ol>
     *
     * @param ex      未预期的异常
     * @param request 当前请求
     * @return 统一响应结果
     */
    @ExceptionHandler(Exception.class)
    public Result<Void> handleException(Exception ex, HttpServletRequest request) {
        // 记录完整堆栈 —— 这是排查线上问题的唯一线索
        log.error("[系统异常] uri={}, method={}", request.getRequestURI(), request.getMethod(), ex);
        // 对外只给通用文案，不泄露任何实现细节
        return Result.fail(ResultCode.INTERNAL_SERVER_ERROR);
    }

    // ==================================================================================
    //  私有工具方法
    // ==================================================================================

    /**
     * 格式化字段校验错误，形如 "quantity: 预约数量必须在 1~2 之间"。
     *
     * @param error 字段错误
     * @return 格式化后的错误描述
     */
    private String formatFieldError(FieldError error) {
        return error.getField() + ": " + error.getDefaultMessage();
    }

    /**
     * 格式化约束违反错误，形如 "size: 每页条数不能超过 100"。
     *
     * @param violation 约束违反信息
     * @return 格式化后的错误描述
     */
    private String formatViolation(ConstraintViolation<?> violation) {
        // propertyPath 形如 "listSessions.size"，取最后一段作为字段名
        String path = violation.getPropertyPath().toString();
        String field = path.contains(".") ? path.substring(path.lastIndexOf('.') + 1) : path;
        return field + ": " + violation.getMessage();
    }
}
