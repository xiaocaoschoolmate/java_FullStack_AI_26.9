package com.smartreserve.controller.client;

import com.smartreserve.common.context.UserContext;
import com.smartreserve.common.result.PageResult;
import com.smartreserve.common.result.Result;
import com.smartreserve.dto.common.PageQuery;
import com.smartreserve.service.SessionService;
import com.smartreserve.vo.session.SessionVO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 场次接口（C端）  对外提供场次列表与详情的查询能力
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Validated
@RestController
    // C 端场次查询的两个接口：/list（分页列表）与 /detail/{id}（详情）。
    // 两个接口都在 JWT 白名单里（未登录可访问）—— 预约平台必须允许游客先看有什么可约，
    // 否则用户连「要不要注册」都判断不了，会直接流失；
    //  但它们不是「完全不需要身份」：登录用户进来时，详情接口会额外算他的限购额度（见下面）。
@RequestMapping("/api/session")
@RequiredArgsConstructor
@Tag(name = "C端-场次", description = "场次浏览与详情查询")
public class SessionController {

    private final SessionService sessionService;

    /**
     * 分页查询场次列表。
     *
     * @param category  类目（可空，空表示全部）
     * @param pageQuery 分页参数
     * @return 场次分页结果
     */
    @Operation(summary = "场次列表", description = "分页查询可预约的场次，支持按类目筛选")
    @GetMapping("/list")
    public Result<PageResult<SessionVO>> listSessions(
            @Parameter(description = "类目：1体检 2疫苗 3景区 4考场 5政务 6餐饮（不传表示全部）")
            @RequestParam(required = false) Integer category,
            @Valid PageQuery pageQuery) {

        log.debug("[场次列表] category={}, current={}, size={}",
                category, pageQuery.safeCurrent(), pageQuery.safeSize());

        PageResult<SessionVO> page = sessionService.pageSessions(category, pageQuery);
        return Result.ok(page);
    }

    /**
     * 查询场次详情。
     *
     * <p>⚠️ 该接口在 JWT 白名单中（未登录可访问），
     * 所以 userId 可能为 null。传入 userId 的作用是让服务端
     * 判断「当前用户是否还有限购额度」。</p>
     *
     * @param sessionId 场次 ID
     * @return 场次详情
     */
    @Operation(summary = "场次详情", description = "查询场次详情，含票种列表与实时库存")
    @GetMapping("/detail/{sessionId}")
    public Result<SessionVO> getSessionDetail(
            @Parameter(description = "场次ID", required = true)
            @PathVariable Long sessionId) {

        Long currentUserId = UserContext.getUserId();

        SessionVO detail = sessionService.getSessionDetail(sessionId, currentUserId);
        return Result.ok(detail);
    }
}
