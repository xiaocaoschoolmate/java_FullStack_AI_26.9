package com.smartreserve.controller.admin;

import com.smartreserve.common.result.Result;
import com.smartreserve.dto.auth.OpsLoginDTO;
import com.smartreserve.service.AuthService;
import com.smartreserve.vo.auth.LoginVO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 运营端鉴权接口  运营账号登录
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Validated
@RestController
@RequestMapping("/api/admin/auth")
@RequiredArgsConstructor
@Tag(name = "运营端-鉴权", description = "运营账号登录")
public class OpsAuthController {

    private final AuthService authService;

    /**
     * 运营账号登录。
     *
     * @param dto 登录参数
     * @return 登录结果（含 token 与角色）
     */
    @Operation(summary = "运营登录",
            description = "用户名 + 密码登录。⚠️ 连续失败 5 次将锁定账号 15 分钟（防暴力破解）")
    //   ① 密码用 BCrypt 校验，不是明文比对、也不是 MD5
    //      BCrypt 自带随机盐 + 计算成本可调，即使数据库被拖走也难以反推原文
    //      而 MD5 已被彩虹表攻破，且相同密码的哈希值相同 —— 一眼就能看出谁和谁用同一个密码
    @PostMapping("/login")
    public Result<LoginVO> login(@Valid @RequestBody OpsLoginDTO dto) {
        // ⚠️ 只打印 username，绝不打印 dto 对象或 password 字段
        log.info("[运营登录请求] username={}", dto.getUsername());

        LoginVO vo = authService.opsLogin(dto);
        return Result.ok(vo, "登录成功");
    }
}
