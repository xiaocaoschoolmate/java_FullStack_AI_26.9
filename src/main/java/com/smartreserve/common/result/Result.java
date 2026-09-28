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
     */
    @Schema(description = "业务响应码，0 表示成功", example = "0")
    private Integer code;

    /**
     * 提示信息。成功时为 "操作成功"，失败时为面向用户的可读文案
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
     *用 {@code Integer.valueOf(0).equals(code)} 而非 {@code code == 0}，
     * 避免 code 为 null 时抛 NullPointerException
     *
     * @return true 表示成功
     */
    public boolean isSuccess() {
        return Integer.valueOf(ResultCode.SUCCESS.getCode()).equals(this.code);
    }
}
