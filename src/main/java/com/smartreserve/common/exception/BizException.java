package com.smartreserve.common.exception;

import com.smartreserve.common.result.IResultCode;
import com.smartreserve.common.result.ResultCode;
import lombok.Getter;

import java.io.Serial;

/**
 * 业务异常
 *
 * <p><b>职责</b>：表达「可预期的业务失败」，是 Service 层向上层传递业务错误的统一载体。</p>
 *
 * <p><b>核心设计决策：为什么用「抛异常」而不是「返回 Result.fail()」</b></p>
 * <table border="1">
 *   <tr><th>维度</th><th>返回错误码</th><th>抛异常（本项目选它）</th></tr>
 *   <tr>
 *     <td>代码整洁度</td>
 *     <td>每一层都要 {@code if (result.isFail()) return result;}，嵌套地狱</td>
 *     <td>Service 只写正常流程，失败直接抛出，由全局处理器统一兜底</td>
 *   </tr>
 *   <tr>
 *     <td>事务回滚</td>
 *     <td>❌ 返回错误码不会触发回滚，需手动 {@code TransactionAspectSupport.setRollbackOnly()}</td>
 *     <td>✅ {@code @Transactional} 默认对 RuntimeException 自动回滚</td>
 *   </tr>
 *   <tr>
 *     <td>错误信息完整性</td>
 *     <td>只能带一个 code，堆栈信息丢失</td>
 *     <td>保留堆栈，便于定位调用链</td>
 *   </tr>
 *   <tr>
 *     <td>性能</td>
 *     <td>无开销</td>
 *     <td>填充堆栈有开销（约微秒级）。⚠️ 因此<b>绝不能</b>把异常用作正常流程控制</td>
 *   </tr>
 * </table>
 *
 * <p><b>性能优化的关键细节</b>：本类重写了 {@code fillInStackTrace()} 返回自身（不填充堆栈）。
 * 原因：业务异常是「预期内的失败」（如库存不足），每秒可能发生上万次，
 * 而堆栈填充是异常里最贵的操作。业务异常不需要堆栈——它需要的是错误码。
 * 需要堆栈的系统异常（NullPointerException 等）仍走 {@code RuntimeException} 的原生实现。</p>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>受检异常 vs 非受检异常</b>：本类继承 {@code RuntimeException}（非受检）。
 *       《阿里巴巴Java开发手册》规定：业务异常必须用非受检异常，
 *       否则每层方法签名都要写 {@code throws}，污染整个调用链。</li>
 *   <li><b>异常链</b>：构造器保留 {@code (message, cause)} 重载，
 *       在「包装底层异常」时传递原始异常，避免丢失根因。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Getter
public class BizException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 业务响应码
     */
    private final int code;

    /**
     * 通过响应码枚举构造（最常用）。
     *
     * @param resultCode 响应码枚举
     */
    public BizException(IResultCode resultCode) {
        // 知识点：super(message) 会触发 fillInStackTrace()，但本类已重写为空实现，所以无性能损耗
        super(resultCode.getMessage());
        this.code = resultCode.getCode();
    }

    /**
     * 通过响应码枚举构造，并覆盖提示文案。
     *
     * <p>使用场景：需要给出更具体的上下文，例如
     * {@code new BizException(ResultCode.ORDER_PER_USER_LIMIT_EXCEEDED,
     * "本场次每人最多预约 2 张，您已预约 2 张")}。</p>
     *
     * @param resultCode 响应码枚举
     * @param message    自定义提示文案
     */
    public BizException(IResultCode resultCode, String message) {
        super(message);
        this.code = resultCode.getCode();
    }

    /**
     * 通过响应码枚举构造，并保留原始异常（用于包装底层异常）。
     *
     * @param resultCode 响应码枚举
     * @param cause      原始异常
     */
    public BizException(IResultCode resultCode, Throwable cause) {
        super(resultCode.getMessage(), cause);
        this.code = resultCode.getCode();
    }

    /**
     * 通过响应码枚举 + 自定义文案 + 原始异常构造。
     *
     * @param resultCode 响应码枚举
     * @param message    自定义提示文案
     * @param cause      原始异常
     */
    public BizException(IResultCode resultCode, String message, Throwable cause) {
        super(message, cause);
        this.code = resultCode.getCode();
    }

    /**
     * 通过自定义 code 与 message 构造（用于对接第三方返回码等特殊场景）。
     *
     * @param code    响应码
     * @param message 提示文案
     */
    public BizException(int code, String message) {
        super(message);
        this.code = code;
    }

    // ==================================================================================
    //  便捷静态工厂 —— 让调用点更短、更易读
    // ==================================================================================

    /**
     * 快速抛出不带自定义文案的业务异常。
     *
     * <p>用法：{@code throw BizException.of(ResultCode.STOCK_NOT_ENOUGH);}</p>
     *
     * @param resultCode 响应码枚举
     * @return 业务异常实例（由调用方 throw）
     */
    public static BizException of(IResultCode resultCode) {
        return new BizException(resultCode);
    }

    /**
     * 快速抛出带自定义文案的业务异常。
     *
     * @param resultCode 响应码枚举
     * @param message    自定义提示文案
     * @return 业务异常实例（由调用方 throw）
     */
    public static BizException of(IResultCode resultCode, String message) {
        return new BizException(resultCode, message);
    }

    /**
     * 条件断言：条件成立时抛出业务异常。
     *
     * <p>用法：{@code BizException.isTrue(order.getStatus() != PAID, ResultCode.ORDER_STATUS_ILLEGAL);}
     * —— 语义比 {@code if (...) throw ...} 更紧凑，接近 Spring 的 {@code Assert} 风格。</p>
     *
     * @param condition  为 true 时抛出异常
     * @param resultCode 响应码枚举
     */
    public static void isTrue(boolean condition, IResultCode resultCode) {
        if (condition) {
            throw new BizException(resultCode);
        }
    }

    /**
     * 条件断言：条件成立时抛出带自定义文案的业务异常。
     *
     * @param condition  为 true 时抛出异常
     * @param resultCode 响应码枚举
     * @param message    自定义提示文案
     */
    public static void isTrue(boolean condition, IResultCode resultCode, String message) {
        if (condition) {
            throw new BizException(resultCode, message);
        }
    }

    /**
     * 空值断言：对象为 null 时抛出业务异常。
     *
     * <p>用法：{@code Order order = BizException.notNull(orderMapper.selectById(id), ResultCode.ORDER_NOT_FOUND);}
     * —— 直接返回非空对象，省掉一次 if 判断。</p>
     *
     * @param obj        待校验对象
     * @param resultCode 响应码枚举
     * @param <T>        对象类型
     * @return 非空的对象本身
     */
    public static <T> T notNull(T obj, IResultCode resultCode) {
        if (obj == null) {
            throw new BizException(resultCode);
        }
        return obj;
    }

    /**
     * 重写 {@code fillInStackTrace()} 为空实现 —— <b>本类最重要的性能优化</b>。
     *
     * <p>知识点：{@code Throwable} 构造时会调用 {@code fillInStackTrace()} 遍历当前线程栈帧，
     * 这是创建异常最昂贵的部分（微秒到毫秒级）。业务异常代表「可预期的失败」
     * （如库存不足、限购超限），在高并发抢票场景下每秒可能抛出上万次，
     * 填充堆栈会造成严重的性能损耗。</p>
     *
     * <p>⚠️ 代价：业务异常的堆栈信息为空，无法通过日志定位「谁抛的」。
     * 这是刻意的取舍——业务异常靠<b>错误码</b>定位，不靠堆栈。
     * 需要堆栈的系统异常请使用 {@code RuntimeException} 或自定义系统异常。</p>
     *
     * @return 当前异常对象自身
     */
    @Override
    public synchronized Throwable fillInStackTrace() {
        return this;
    }
}
