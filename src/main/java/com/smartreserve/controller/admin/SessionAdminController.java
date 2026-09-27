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
 *
 * <p><b>职责</b>：运营创建、发布、下架场次。</p>
 *
 * <p><b>一、为什么 C 端与运营端要分成两个 Controller</b></p>
 * <table border="1">
 *   <tr><th>维度</th><th>C端 SessionController</th><th>运营端 SessionAdminController</th></tr>
 *   <tr><td>路径前缀</td><td>{@code /api/session}</td><td>{@code /api/admin/session}</td></tr>
 *   <tr><td>鉴权要求</td><td>浏览免登录</td><td>⚠️ <b>必须登录 + 角色校验</b></td></tr>
 *   <tr><td>可执行操作</td><td>只读</td><td>写（创建/发布/下架）</td></tr>
 *   <tr><td>返回字段</td><td>面向用户（含剩余库存、可预约状态）</td>
 *       <td>面向运营（含内部字段、操作审计）</td></tr>
 *   <tr><td>限流策略</td><td>严格（防黄牛）</td><td>宽松（内部使用）</td></tr>
 * </table>
 * <p>合并成一个 Controller 的代价：鉴权逻辑要靠 if-else 区分，
 * 极易出现「某个写接口忘了加权限校验」的漏洞。
 * <b>按「访问者」拆分，比按「资源」拆分更安全。</b></p>
 *
 * <p><b>二、⚠️ 运营端接口的三个安全要点</b></p>
 * <ol>
 *   <li><b>路径隔离</b>：统一前缀 {@code /api/admin/**}，
 *       便于网关层做统一拦截（如只允许内网 IP 访问）。</li>
 *   <li><b>角色校验</b>：由拦截器统一校验（本项目在 {@code biz.jwt.white-list} 之外，
 *       所以默认需要登录）。⚠️ 细粒度权限（如「只有超管能下架」）
 *       应在 Service 层或自定义注解里实现。</li>
 *   <li><b>操作审计</b>：所有写操作必须记录 {@code t_audit_log}
 *       （谁、何时、改了什么、改前改后）。本项目通过 AOP 切面统一实现（W1 任务）。</li>
 * </ol>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>为什么用 {@code @RequestParam} 传下架原因而不是请求体</b>：
 *       单参数场景下用 {@code @RequestParam} 更简洁；
 *       ⚠️ 但「原因」这类可能较长的文本，生产环境建议用请求体
 *       （URL 长度有限制，且敏感信息会出现在访问日志里）。</li>
 *   <li><b>返回 {@code Result<Void>}</b>：写操作通常不需要返回数据，
 *       但保留 {@code Result} 包装是为了让前端统一处理
 *       （判断 {@code code === 0}），无需为写接口单独写逻辑。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Validated
@RestController
    // 【这个类在干嘛】运营端场次管理：列表/详情/创建/更新/删除/发布/下架 共 7 个接口。
    //   ① 与 C 端 SessionController 的关键区别：这里【能看所有状态的场次】（草稿、待发布、已下架），
    //      因为运营要管理全生命周期，而 C 端只该看到对外可见的；
    //   ② 路径前缀是 /api/admin/** —— AuthInterceptor 会校验 token 的 userType 必须是运营账号（防止 C 端 token 越权）。
@RequestMapping("/api/admin/session")
@RequiredArgsConstructor
@Tag(name = "运营端-场次管理", description = "场次的创建、发布与下架")
public class SessionAdminController {

    private final SessionService sessionService;

    // ==================================================================================
    //  一、查询
    // ==================================================================================

    /**
     * 分页查询场次（运营端，<b>可看所有状态</b>）。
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
     * 查询场次详情（运营端）。
     *
     * <p>⚠️ 与 C 端详情接口的区别：运营端返回的 {@code version} 字段
     * 是<b>编辑时必须回传</b>的（用于乐观锁）。</p>
     *
     * @param sessionId 场次 ID
     * @return 场次详情
     */
    @Operation(summary = "场次详情（运营端）",
            description = "查询场次详情。返回的 version 字段在编辑时必须原样回传（乐观锁）")
    @GetMapping("/detail/{sessionId}")
    public Result<SessionVO> getSessionDetail(
            @Parameter(description = "场次ID", required = true)
            @PathVariable Long sessionId) {

        // 运营端不判断限购额度，userId 传 null
        SessionVO detail = sessionService.getSessionDetail(sessionId, null);
        return Result.ok(detail);
    }

    // ==================================================================================
    //  二、写操作
    // ==================================================================================

    /**
     * 创建场次。
     *
     * @param dto 创建参数
     * @return 新场次 ID
     */
    @Operation(summary = "创建场次", description = "创建场次及其票种，初始状态为草稿，需显式发布才对外可见")
    // 【这行注解在干嘛】给这个接口挂上操作审计 —— OpLogAspect 会在方法执行前后拦截，把这次操作记进 t_audit_log。
    //   ① 记什么：谁（opsUserId + 姓名）、什么时候、做了什么（action）、对象是谁（targetType + targetId），
    //      以及【变更前后快照】—— 只记「张三下架了场次」不够，要能回放 status: 30 → 60 才有追责和修数据的价值；
    //   ② 为什么用注解而不是在每个方法里手写 log：审计是横切关注点，写在切面里业务代码保持干净，
    //      而且「忘记写审计」的风险从「每个新接口」降低到「忘记加注解」这一步（一眼可见）。
    @OpLog(action = "SESSION_CREATE", targetType = "SESSION", description = "创建场次",
            recordResult = true)
    // 【这个接口在干嘛】创建场次（含票种），是整条业务链路的起点。
    //   ① 注意创建出来的是「草稿」状态，C 端看不到 —— 必须先调 publish 才对外可见，
    //      这是刻意的两步：给运营一个「先建好、检查无误、再放出去」的缓冲；
    //   ② 入参 SessionCreateDTO 用 @NotEmpty 校验「至少一个票种」，并 @Valid 递归校验嵌套对象 ——
    //      ⚠️ 嵌套校验必须加 @Valid，否则内层 DTO 的注解不会生效（最常见的校验失效原因）。
    @PostMapping("/create")
    public Result<Long> createSession(@Valid @RequestBody SessionCreateDTO dto) {
        Long opsUserId = currentOpsUserId();

        log.info("[运营创建场次] title={}, category={}, ticketTypeCount={}, opsUserId={}",
                dto.getTitle(), dto.getCategory(), dto.getTicketTypes().size(), opsUserId);

        Long sessionId = sessionService.createSession(dto, opsUserId);
        return Result.ok(sessionId, "场次创建成功，请发布后对外可见");
    }

    /**
     * 更新场次。
     *
     * <p>⚠️ <b>可更新字段受限</b>：库存与状态<b>不在</b>可更新范围内 ——
     * 库存由 Redis 管理、状态必须走状态机。</p>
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
     * 删除场次（逻辑删除）。
     *
     * <p>⚠️ 已产生订单的场次不可删除，请改用「下架」。</p>
     *
     * @param sessionId 场次 ID
     * @return 操作结果
     */
    @Operation(summary = "删除场次",
            description = "⚠️ 逻辑删除，且已产生订单的场次不可删除。停止预约请使用「下架」接口")
    // 【这行注解在干嘛】删除场次也记审计（并且描述里标了「高危操作」）。
    //   ① 为什么删除是高危：它会改变对 C 端的可见性，误删会让用户搜不到场次、产生投诉；
    //   ② 所以必须在审计日志里留下「谁删的、删前的完整快照」，出问题能定位到人和当时的场次状态。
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
     * 发布场次。
     *
     * @param sessionId 场次 ID
     * @return 操作结果
     */
    @Operation(summary = "发布场次", description = "把草稿/待发布状态的场次置为已发布，到达放票时间后自动开售")
    @OpLog(action = "SESSION_PUBLISH", targetType = "SESSION", description = "发布场次")
    // 【这个接口在干嘛】发布场次，让它对 C 端可见。
    //   ① 「发布」不等于「开售」：发布只是改变可见性；真正到点放票 + **预热 Redis 库存**
    //      是定时任务 SessionSaleTask 在开售时间到达时做的；
    //   ② ⚠️ 预热这一步很关键：不预热的话 Redis 库存键不存在，抢票会直接返回「库存尚未就绪」，
    //      我在压测中就遇到过 ON_SALE 但库存键缺失的场次（见 README 缺口 #15）。
    @PostMapping("/publish/{sessionId}")
    public Result<Void> publishSession(
            @Parameter(description = "场次ID", required = true)
            @PathVariable Long sessionId) {

        sessionService.publishSession(sessionId, currentOpsUserId());
        return Result.ok(null, "场次已发布");
    }

    /**
     * 下架场次。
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
    // 【这个接口在干嘛】下架场次（运营手动停售）。
    //   ① 为什么不直接删除：已经产生的订单要继续有效，删除会让历史订单查不到场次信息；
    //   ② 为什么下架原因用 @RequestParam 而不是请求体：单参数场景下更简洁（注释里也写了这个取舍）；
    //      但生产环境更推荐请求体 —— URL 长度有限，且原因这类文本会出现在访问日志里。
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
     * 获取当前运营账号 ID（用于审计日志）。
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
