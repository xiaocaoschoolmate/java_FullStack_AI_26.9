package com.smartreserve.controller.admin;

import com.smartreserve.common.annotation.OpLog;
import com.smartreserve.common.context.UserContext;
import com.smartreserve.common.result.PageResult;
import com.smartreserve.common.result.Result;
import com.smartreserve.dto.common.PageQuery;
import com.smartreserve.dto.session.SessionCreateDTO;
import com.smartreserve.dto.session.SessionUpdateDTO;
import com.smartreserve.service.SessionService;
import com.smartreserve.vo.session.SessionVO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 场次管理接口（运营端）
 * 运营创建、发布、下架场次
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Validated
@RestController
@RequestMapping("/api/admin/session")
@RequiredArgsConstructor
@Tag(name = "运营端-场次管理", description = "场次的创建、发布与下架")
public class SessionAdminController {

    private final SessionService sessionService;


    //  一、查询

    /**
     * 分页查询场次（运营端，<b>可看所有状态</b>）
     *
     * @param status    状态筛选（可空）
     * @param category  类目筛选（可空）
     * @param pageQuery 分页参数
     * @return 场次分页结果
     */
    @Operation(summary = "场次列表（运营端）",
            description = "分页查询所有状态的场次（含草稿、待发布、已下架），支持按状态与类目筛选")
    @GetMapping("/list")
    public Result<PageResult<SessionVO>> listSessions(
            @Parameter(description = "状态：0草稿 10待发布 20已发布 30放票中 40已售罄 50已结束 60已下架")
            @RequestParam(required = false) Integer status,
            @Parameter(description = "类目：1体检 2疫苗 3景区 4考场 5政务 6餐饮")
            @RequestParam(required = false) Integer category,
            @Valid PageQuery pageQuery) {

        PageResult<SessionVO> page = sessionService.pageAdminSessions(status, category, pageQuery);
        return Result.ok(page);
    }

    /**
     * 查询场次详情（运营端）
     *
     * @param sessionId 场次 ID
     * @return 场次详情
     */
    @Operation(summary = "场次详情（运营端）",
            description = "查询场次详情。返回的 version 字段在编辑时必须原样回传（乐观锁）")
    @GetMapping("/detail/{sessionId}")
    public Result<SessionVO> getSessionDetail(@Parameter(description = "场次ID", required = true)
                                                  @PathVariable Long sessionId) {

        // 运营端不判断限购额度，userId 传 null
        SessionVO detail = sessionService.getSessionDetail(sessionId, null);
        return Result.ok(detail);
    }

    // ==================================================================================
    //  二、写操作
    // ==================================================================================

    /**
     * 创建场次
     *
     * @param dto 创建参数
     * @return 新场次 ID
     */
    @Operation(summary = "创建场次", description = "创建场次及其票种，初始状态为草稿，需显式发布才对外可见")
    @OpLog(action = "SESSION_CREATE", targetType = "SESSION", description = "创建场次",
            recordResult = true)
    @PostMapping("/create")
    public Result<Long> createSession(@Valid @RequestBody SessionCreateDTO dto) {
        Long opsUserId = currentOpsUserId();

        log.info("[运营创建场次] title={}, category={}, ticketTypeCount={}, opsUserId={}",
                dto.getTitle(), dto.getCategory(), dto.getTicketTypes().size(), opsUserId);

        Long sessionId = sessionService.createSession(dto, opsUserId);
        return Result.ok(sessionId, "场次创建成功，请发布后对外可见");
    }

    /**
     * 更新场次
     *
     * @param dto 更新参数
     * @return 操作结果
     */
    @Operation(summary = "更新场次",
            description = "更新场次的非关键信息。⚠️ 库存与状态不可通过本接口修改；"
                    + "必须回传 version 字段（乐观锁），否则会覆盖他人的修改")
    @OpLog(action = "SESSION_UPDATE", targetType = "SESSION", description = "更新场次")
    @PostMapping("/update")
    public Result<Void> updateSession(@Valid @RequestBody SessionUpdateDTO dto) {
        Long opsUserId = currentOpsUserId();

        log.info("[运营更新场次] sessionId={}, opsUserId={}", dto.getId(), opsUserId);

        sessionService.updateSession(dto, opsUserId);
        return Result.ok(null, "场次更新成功");
    }

    /**
     * 删除场次（逻辑删除）
     *
     *  已产生订单的场次不可删除，请改用「下架」
     *
     * @param sessionId 场次 ID
     * @return 操作结果
     */
    @Operation(summary = "删除场次",
            description = "⚠️ 逻辑删除，且已产生订单的场次不可删除。停止预约请使用「下架」接口")
    //   为什么删除是高危：它会改变对 C 端的可见性，误删会让用户搜不到场次、产生投诉；
    //   所以必须在审计日志里留下「谁删的、删前的完整快照」，出问题能定位到人和当时的场次状态。
    @OpLog(action = "SESSION_DELETE", targetType = "SESSION",
            description = "删除场次（高危操作）")
    @DeleteMapping("/{sessionId}")
    public Result<Void> deleteSession(
            @Parameter(description = "场次ID", required = true)
            @PathVariable Long sessionId) {

        log.warn("[运营删除场次] sessionId={}, opsUserId={}", sessionId, currentOpsUserId());

        sessionService.deleteSession(sessionId, currentOpsUserId());
        return Result.ok(null, "场次已删除");
    }

    /**
     * 发布场次
     *
     * @param sessionId 场次 ID
     * @return 操作结果
     */
    @Operation(summary = "发布场次", description = "把草稿/待发布状态的场次置为已发布，到达放票时间后自动开售")
    @OpLog(action = "SESSION_PUBLISH", targetType = "SESSION", description = "发布场次")
    //    「发布」不等于「开售」：发布只是改变可见性；真正到点放票 + **预热 Redis 库存**
    //     是定时任务 SessionSaleTask 在开售时间到达时做的；
    //     预热这一步很关键：不预热的话 Redis 库存键不存在，抢票会直接返回「库存尚未就绪」，
    @PostMapping("/publish/{sessionId}")
    public Result<Void> publishSession(
            @Parameter(description = "场次ID", required = true)
            @PathVariable Long sessionId) {

        sessionService.publishSession(sessionId, currentOpsUserId());
        return Result.ok(null, "场次已发布");
    }

    /**
     * 下架场次
     *
     * <p>⚠️ <b>逻辑下架，不物理删除</b>：已产生的订单仍需继续走完流程。</p>
     *
     * @param sessionId 场次 ID
     * @param reason    下架原因
     * @return 操作结果
     */
    @Operation(summary = "下架场次",
            description = "下架场次。已生成的订单不受影响，仍可正常支付与核销")
    @OpLog(action = "SESSION_OFFLINE", targetType = "SESSION",
            description = "下架场次（高危操作，影响所有未支付订单）")
    //   为什么不直接删除：已经产生的订单要继续有效，删除会让历史订单查不到场次信息；
    //   为什么下架原因用 @RequestParam 而不是请求体：单参数场景下更简洁（注释里也写了这个取舍）；
    //    但生产环境更推荐请求体 —— URL 长度有限，且原因这类文本会出现在访问日志里。
    @PostMapping("/offline/{sessionId}")
    public Result<Void> offlineSession(
            @Parameter(description = "场次ID", required = true)
            @PathVariable Long sessionId,
            @Parameter(description = "下架原因（用于审计）")
            @RequestParam(required = false, defaultValue = "运营手动下架") String reason) {

        log.warn("[运营下架场次] sessionId={}, reason={}, opsUserId={}",
                sessionId, reason, currentOpsUserId());

        sessionService.offlineSession(sessionId, reason, currentOpsUserId());
        return Result.ok(null, "场次已下架");
    }

    // ==================================================================================
    //  私有辅助方法
    // ==================================================================================

    /**
     * 获取当前运营账号 ID（用于审计日志）
     *
     * <p>⚠️ 与 C 端同理，运营身份只能来自服务端签发的凭证，
     * 不能从请求参数接收。</p>
     *
     * @return 运营账号 ID
     * @throws com.smartreserve.common.exception.BizException 未登录时抛出
     */
    private Long currentOpsUserId() {
        Long opsUserId = UserContext.getOpsUserId();
        if (opsUserId == null) {
            // 运营端接口必须登录；未登录说明鉴权模块未接入或 Token 无效
            throw new com.smartreserve.common.exception.BizException(
                    com.smartreserve.common.result.ResultCode.OPS_USER_NOT_FOUND,
                    "运营端未登录或登录已过期");
        }
        return opsUserId;
    }
}
