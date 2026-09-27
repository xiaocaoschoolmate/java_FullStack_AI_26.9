package com.smartreserve.common.result;

/**
 * 响应码契约接口
 *
 * <p><b>职责</b>：定义「响应码 + 提示文案」的最小契约，让框架级响应码（{@link ResultCode}）
 * 与各业务模块自定义响应码（如 AiResultCode）能被 {@link Result} 统一接纳。</p>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ol>
 *   <li><b>面向接口而非枚举</b>：Java 的 enum 不能继承 enum，若 {@code Result} 只接受
 *       {@code ResultCode} 枚举，业务模块就无法扩展自己的错误码。
 *       定义一个接口让枚举去实现，是「枚举扩展性」的标准解法。</li>
 *   <li><b>为什么不用魔法数字</b>：遵循《阿里巴巴Java开发手册》——
 *       不允许任何魔法值直接出现在代码中，错误码必须集中定义、可检索、可枚举。</li>
 * </ol>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
public interface IResultCode {

    /**
     * 获取响应码
     *
     * @return 响应码，0 表示成功，其余表示各类错误
     */
    int getCode();

    /**
     * 获取默认提示文案
     *
     * @return 面向用户的提示信息
     */
    String getMessage();
}
