package com.smartreserve.common.result;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.smartreserve.common.constant.BizConstants;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.experimental.Accessors;
import org.slf4j.MDC;

import java.io.Serial;
import java.io.Serializable;

/**
 * 统一响应结果包装类
 *
 * <p><b>职责</b>：作为所有 HTTP 接口的唯一返回结构，让前端只需处理一种响应格式。</p>
 *
 * <p><b>为什么必须有统一返回体（设计决策解释）</b>：</p>
 * <ol>
 *   <li><b>前端只需写一次拦截器</b>：判断 {@code code === 0} 即成功，否则弹 message。
 *       若各接口返回结构不一，前端要为每个接口写不同的错误处理。</li>
 *   <li><b>HTTP 状态码与业务码解耦</b>：HTTP 200 表示「网络层成功」，业务码表示「业务层成功」。
 *       若用 HTTP 4xx/5xx 表达业务失败，会被浏览器/网关/CDN 拦截改写，反而不可控。</li>
 *   <li><b>可携带链路追踪 ID</b>：出现线上问题时，用户截个图就能提供 traceId，
 *       运维直接拿它去日志系统检索整条链路，无需复现。</li>
 * </ol>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li>{@code @JsonInclude(NON_NULL)}：值为 null 的字段不参与序列化，
 *       可显著减小响应体体积（高 QPS 下带宽收益可观）。</li>
 *   <li>{@code @Accessors(chain = true)}：Lombok 生成链式 setter，让构建代码更流畅。</li>
 *   <li>{@code MDC}：SLF4J 的 Mapped Diagnostic Context，基于 ThreadLocal 存储请求上下文。
 *       ⚠️ 注意 ThreadLocal 不会跨线程传递，异步线程中需手动透传（本项目在 MQ 消息里携带）。</li>
 *   <li>{@code @Serial}：JDK 14+ 用于显式声明 serialVersionUID 的注解，
 *       替代传统的 {@code private static final long serialVersionUID} 写法。</li>
 * </ul>
 *
 * <p><b>使用示例</b>：</p>
 * <pre>{@code
 * // 成功
 * return Result.ok(orderVO);
 * // 成功但需要自定义提示
 * return Result.ok(orderVO, "预约成功，请在 15 分钟内完成支付");
 * // 业务失败（抛异常，由 GlobalExceptionHandler 兜底 —— 推荐写法）
 * throw new BizException(ResultCode.STOCK_NOT_ENOUGH);
 * // 业务失败（直接返回）
 * return Result.fail(ResultCode.STOCK_NOT_ENOUGH);
 * }</pre>
 *
 * @param <T> 业务数据类型
 * @author smart-reserve
 * @since 1.0.0
 */
@Data
@Accessors(chain = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
@Schema(description = "统一响应结果")
public class Result<T> implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 业务响应码。0 表示成功，非 0 表示失败。
     * <p>前端判定成功的唯一依据是 {@code code == 0}，而非 HTTP 状态码。</p>
     */
    @Schema(description = "业务响应码，0 表示成功", example = "0")
    private Integer code;

    /**
     * 提示信息。成功时为 "操作成功"，失败时为面向用户的可读文案。
     * <p>⚠️ 原则：失败文案必须「对用户有意义且不暴露技术细节」。
     * 例如返回 "库存不足，手慢了" 而不是 "Redis DECRBY returned -1"。</p>
     */
    @Schema(description = "提示信息", example = "操作成功")
    private String message;

    /**
     * 业务数据。失败时为 null（配合 NON_NULL 不参与序列化）。
     */
    @Schema(description = "业务数据")
    private T data;

    /**
     * 链路追踪 ID。用于把「用户反馈的问题」与「服务端日志」关联起来。
     */
    @Schema(description = "链路追踪 ID，排查问题时提供给运维", example = "8f3a2b1c9d4e5f60")
    private String traceId;

    /**
     * 服务端响应时间戳（毫秒）。前端可用于计算时钟偏移或排查缓存问题。
     */
    @Schema(description = "服务端时间戳（毫秒）")
    private Long timestamp;

    /**
     * 私有构造器 —— 强制通过静态工厂方法创建，避免调用方直接 new 导致字段漏填。
     * <p>知识点：这是《Effective Java》推荐的「静态工厂方法优于构造器」实践。</p>
     */
    private Result() {
    }

    // ==================================================================================
    //  成功响应
    // ==================================================================================

    /**
     * 成功响应，无数据（用于删除、取消等无返回值的操作）。
     *
     * @param <T> 业务数据类型
     * @return 成功结果
     */
    public static <T> Result<T> ok() {
        return build(ResultCode.SUCCESS.getCode(), ResultCode.SUCCESS.getMessage(), null);
    }

    /**
     * 成功响应，带数据。
     *
     * @param data 业务数据
     * @param <T>  业务数据类型
     * @return 成功结果
     */
    public static <T> Result<T> ok(T data) {
        return build(ResultCode.SUCCESS.getCode(), ResultCode.SUCCESS.getMessage(), data);
    }

    /**
     * 成功响应，带数据与自定义提示。
     *
     * @param data    业务数据
     * @param message 自定义提示，例如 "预约成功，请在 15 分钟内完成支付"
     * @param <T>     业务数据类型
     * @return 成功结果
     */
    public static <T> Result<T> ok(T data, String message) {
        return build(ResultCode.SUCCESS.getCode(), message, data);
    }

    // ==================================================================================
    //  失败响应
    // ==================================================================================

    /**
     * 失败响应，使用默认系统错误码。
     *
     * @param <T> 业务数据类型
     * @return 失败结果
     */
    public static <T> Result<T> fail() {
        return build(ResultCode.INTERNAL_SERVER_ERROR.getCode(),
                ResultCode.INTERNAL_SERVER_ERROR.getMessage(), null);
    }

    /**
     * 失败响应，指定响应码枚举（最常用）。
     *
     * @param resultCode 响应码枚举
     * @param <T>        业务数据类型
     * @return 失败结果
     */
    public static <T> Result<T> fail(IResultCode resultCode) {
        return build(resultCode.getCode(), resultCode.getMessage(), null);
    }

    /**
     * 失败响应，指定响应码枚举并覆盖提示文案。
     * <p>使用场景：同一个错误码需要给出更具体的上下文，例如
     * 「超出本场次限购数量」→「本场次每人最多预约 2 张，您已预约 2 张」。</p>
     *
     * @param resultCode 响应码枚举
     * @param message    自定义提示文案
     * @param <T>        业务数据类型
     * @return 失败结果
     */
    public static <T> Result<T> fail(IResultCode resultCode, String message) {
        return build(resultCode.getCode(), message, null);
    }

    /**
     * 失败响应，直接指定 code 与 message（用于对接第三方返回码等特殊场景）。
     *
     * @param code    响应码
     * @param message 提示文案
     * @param <T>     业务数据类型
     * @return 失败结果
     */
    public static <T> Result<T> fail(int code, String message) {
        return build(code, message, null);
    }

    // ==================================================================================
    //  内部工具方法
    // ==================================================================================

    /**
     * 统一构建入口，保证 traceId 与 timestamp 在所有响应中都被填充。
     *
     * @param code    响应码
     * @param message 提示文案
     * @param data    业务数据
     * @param <T>     业务数据类型
     * @return 构建好的响应结果
     */
    private static <T> Result<T> build(int code, String message, T data) {
        Result<T> result = new Result<>();
        result.setCode(code);
        result.setMessage(message);
        result.setData(data);
        // 从 MDC 取当前请求的 traceId（由 TraceIdFilter 写入）
        result.setTraceId(MDC.get(BizConstants.MDC_TRACE_ID));
        result.setTimestamp(System.currentTimeMillis());
        return result;
    }

    /**
     * 判断是否为成功响应。
     * <p>知识点：用 {@code Integer.valueOf(0).equals(code)} 而非 {@code code == 0}，
     * 避免 code 为 null 时抛 NullPointerException。</p>
     *
     * @return true 表示成功
     */
    public boolean isSuccess() {
        return Integer.valueOf(ResultCode.SUCCESS.getCode()).equals(this.code);
    }
}
