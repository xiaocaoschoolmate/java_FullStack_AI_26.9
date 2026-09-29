package com.smartreserve.common.result;

/**
 * 响应码契约接口  业务模块扩展自己的错误码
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
