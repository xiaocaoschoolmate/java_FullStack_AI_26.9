package com.smartreserve.service;

import com.smartreserve.dto.auth.LoginDTO;
import com.smartreserve.dto.auth.OpsLoginDTO;
import com.smartreserve.vo.auth.LoginVO;

/**
 * 鉴权服务接口  手机验证码发送、C 端登录（含自动注册）、运营端登录、登出
 *
 * @author smart-reserve
 * @since 1.0.0
 */
public interface AuthService {

    /**
     * 发送手机验证码。
     *
     * @param mobile 手机号
     * @param clientIp 客户端 IP（用于 IP 维度限流，可传 null）
     */
    void sendVerifyCode(String mobile, String clientIp);

    /**
     * C 端用户登录（手机号 + 验证码，不存在则自动注册）。
     *
     * @param dto 登录参数
     * @return 登录结果（含 token）
     */
    LoginVO loginByMobile(LoginDTO dto);

    /**
     * 运营账号登录（用户名 + 密码）。
     *
     * @param dto 登录参数
     * @return 登录结果（含 token）
     */
    LoginVO opsLogin(OpsLoginDTO dto);

    /**
     * 登出（把 token 加入黑名单）。
     *
     * @param token 当前请求携带的 token
     */
    void logout(String token);
}
