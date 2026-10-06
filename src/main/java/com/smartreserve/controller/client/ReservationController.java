package com.smartreserve.controller.client;

import com.alibaba.csp.sentinel.annotation.SentinelResource;
import com.alibaba.csp.sentinel.slots.block.BlockException;
import com.smartreserve.common.annotation.RateLimit;
import com.smartreserve.common.context.UserContext;
import com.smartreserve.common.result.PageResult;
import com.smartreserve.common.result.Result;
import com.smartreserve.common.result.ResultCode;
import com.smartreserve.config.SentinelConfig;
import com.smartreserve.dto.reservation.ReservationQueryDTO;
import com.smartreserve.dto.reservation.ReservationSubmitDTO;
import com.smartreserve.service.ReservationOrderService;
import com.smartreserve.service.WaitlistService;
import com.smartreserve.vo.reservation.ReservationOrderVO;
import com.smartreserve.vo.reservation.WaitlistVO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 预约接口（C端）
 *
 * <p><b>【在业务链路中的位置和作用】</b></p>
 * <pre>
 *   【本类】HTTP 入口
 *     ├─ @SentinelResource → Sentinel 限流（单机总量，滑动窗口）
 *     ├─ @RateLimit        → 自研限流（按用户/IP 维度，固定窗口）
 *     ├─ 参数校验           @Valid + JSR-380
 *     ├─ 身份获取           UserContext（由 AuthInterceptor 从 JWT 写入）
 *     └─ 调用 Service
 * </pre>
 *
 * <p><b>⚠️ 为什么同时用两种限流</b></p>
 * <table border="1">
 *   <tr><th>维度</th><th>Sentinel</th><th>@RateLimit</th></tr>
 *   <tr><td>限流粒度</td><td>单机<b>总量</b>（所有用户共享阈值）</td>
 *       <td><b>按用户/IP</b> 独立计数</td></tr>
 *   <tr><td>算法</td><td>滑动窗口（无临界突刺）</td><td>固定窗口（有临界突刺）</td></tr>
 *   <tr><td>保护目标</td><td>保护<b>后端服务</b>不被总流量打垮</td>
 *       <td>保护<b>公平性</b> —— 单个用户/脚本刷不影响别人</td></tr>
 *   <tr><td>存储</td><td>本地内存（无网络开销）</td><td>Redis（有网络开销但集群一致）</td></tr>
 * </table>
 * <p><b>两者是互补关系</b>：Sentinel 挡住「总量洪峰」，
 * @RateLimit 挡住「单用户刷单」。缺任何一个都有防护盲区。</p>
 *
 * <p><b>【涉及的技术原理】</b></p>
 * <ol>
 *   <li><b>⚠️ {@code blockHandler} 的签名要求（极易踩坑）</b>：
 *       <pre>
 *   必须满足全部条件，否则会在【触发限流时】才抛 NoSuchMethodException：
 *     ① 与原方法参数列表【完全一致】（顺序、类型都不能变）
 *     ② 末尾额外加一个 BlockException 参数
 *     ③ 返回类型与原方法相同
 *     ④ 必须是 public，且与资源方法在【同一个类】中
 *     ⑤ 推荐声明为 static（避免依赖实例状态）
 *       </pre>
 *       <b>这个坑的隐蔽性在于</b>：签名不对时，正常请求完全正常，
 *       只有限流触发的那一刻才会报错 —— 而限流在生产环境是低频事件，
 *       很可能上线很久都没被发现，一旦流量高峰就暴露。</li>
 *
 *   <li><b>为什么 @SentinelResource 的 value 用常量而不是字符串</b>：
 *       {@code SentinelConfig.RESOURCE_RESERVATION_SUBMIT} 是常量，
 *       而规则配置里也用同一个常量 ——
 *       <b>保证「注解的资源名」与「规则的资源名」永远一致</b>。
 *       若两边都写字面量，改一处忘一处会导致「规则配了但不生效」，
 *       且不报任何错误。</li>
 * </ol>
 *
 * <p><b>【业务边界处理】</b></p>
 * <table border="1">
 *   <tr><th>边界场景</th><th>处理方式</th></tr>
 *   <tr><td>未登录调用</td>
 *       <td>返回 401。⚠️ <b>绝不从请求参数接收 userId</b> ——
 *           那是水平越权漏洞（改成别人的 ID 就能操作他人订单）</td></tr>
 *   <tr><td>Sentinel 未初始化</td>
 *       <td>默认放行（fail-open）—— 限流是保护性措施，不是正确性要求</td></tr>
 *   <tr><td>两个限流同时触发</td>
 *       <td>先触发的那个生效（@RateLimit 的 order=20 早于 Sentinel 切面），
 *           返回对应错误码，用户体验一致（都是「人数过多，请稍后重试」）</td></tr>
 *   <tr><td>requestId 未传或重复</td>
 *       <td>未传 → 参数校验拦截（400）；
 *           重复 → 幂等机制返回「请勿重复提交」</td></tr>
 * </table>
 *
 * <p><b>【并发扩大 10 倍会先出什么问题】</b></p>
 * <ol>
 *   <li><b>最先出问题：Sentinel 的单机阈值与集群总量的错配</b>。
 *       Sentinel 是单机限流，若配 2000 QPS 且部署 5 个实例，
 *       集群总入口是 10000 QPS，而数据库可能只能承受 2000。
 *       <b>应对</b>：① 用 Sentinel 集群流控；
 *       ② 或按实例数下调单机阈值（扩容时要记得改）。</li>
 *   <li><b>其次是 @RateLimit 的 Redis 往返</b>。
 *       每次请求多一次 Lua 调用。QPS 扩大 10 倍后，
 *       Redis 上「限流 + 限购 + 库存预扣」三次 Lua 叠加，
 *       <b>会先打满 Redis 的 CPU</b>。
 *       <b>应对</b>：把「限购占用 + 库存预扣」合并成一个 Lua 脚本。</li>
 *   <li><b>再次是 {@code UserContext} 的 ThreadLocal 开销</b>。
 *       虽然单次开销极小，但在 10 万 QPS 下累积也可观。
 *       不过这不是瓶颈 —— 真正的瓶颈永远是 Redis 和 DB。</li>
 * </ol>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Validated
@RestController
@RequestMapping("/api/reservation")
@RequiredArgsConstructor
@Tag(name = "C端-预约", description = "抢票、取消、支付、候补、订单查询")
public class ReservationController {

    private final ReservationOrderService reservationOrderService;
    private final WaitlistService waitlistService;

    // ==================================================================================
    //  一、抢票（核心接口）
    // ==================================================================================

    /**
     * 提交预约（抢票）。
     *
     * <p><b>⚠️ 这是全系统最重要的接口</b>，限流配置了两层：</p>
     * <ol>
     *   <li>{@code @RateLimit}：按用户维度，单用户每秒最多 5 次（防连点、防脚本）</li>
     *   <li>{@code @SentinelResource}：单机总量限流（防整体流量洪峰打垮后端）</li>
     * </ol>
     *
     * @param dto 预约参数
     * @return 订单号
     */
    @Operation(summary = "提交预约（抢票）",
            description = "提交预约请求。成功返回订单号与支付倒计时；"
                    + "库存不足返回「已售罄」；同一 requestId 重复提交会被幂等拦截")
    // 【这行注解在干嘛】第一层限流：按【单用户】维度限制「每秒最多 5 次」抢票请求。
    //   ① 为什么维度是 USER 而不是 IP：同一个 WiFi 下可能有很多真实用户（一家公司一个出口 IP），
    //      按 IP 限会误伤；而按 userId 限，挡的正是「一个账号连点/脚本刷」这种异常行为。
    //   ② 实现方式是 Redis Lua 固定窗口（INCR + 首次设置 EXPIRE 的原子组合）——
    //      放在 Redis 而不是本地内存，是因为将来多实例部署时本地计数会各算一份、限不住。
    @RateLimit(key = "reservation:submit", limit = 5, window = 1,
            dimension = RateLimit.Dimension.USER,
            message = "操作过于频繁，请稍后再试")
    // 【这行注解在干嘛】第二层限流：Sentinel 按【单机总量】限制抢票接口 QPS（当前配 100 QPS）。
    //   ① 为什么两层都要有 —— 缺任何一个都有防护盲区：
    //      · 只有总量限流：一个脚本能吃掉全部配额，其他真实用户被挤掉；
    //      · 只有单用户限流：挡不住「大量真实用户同时涌入」这种自然洪峰（每人 1 次也够打垮系统）。
    //   ② 为什么选「快速失败」而不是排队：抢票场景里排队没有意义 —— 等 10 秒后票早卖完了，
    //      不如立刻告诉用户失败；这也避免了排队把 Tomcat 线程占满、拖垮其他接口。
    //   ③ blockHandler 指定被限流时的处理方法（见下面的 submitBlockHandler）。
    @SentinelResource(value = SentinelConfig.RESOURCE_RESERVATION_SUBMIT,
            blockHandler = "submitBlockHandler")
    @PostMapping("/submit")
    // 【这个方法在干嘛】抢票接口的入口 —— 注意它非常薄：校验入参 + 取用户身份 + 转发给 Service。
    //   ① @Valid 触发 JSR-380 参数校验：DTO 上声明了 @NotNull(sessionId/ticketTypeId)、
    //      @Min(1)/@Max(2)(数量上限 2 张)、@NotBlank(requestId 幂等号必填)，校验不过直接返回 400；
    //      把校验放在 DTO 上而不是方法体里写 if，是为了「约束跟着数据结构走」，复用性更好。
    //   ② 为什么 Controller 不写业务逻辑：业务要能被定时任务、MQ 消费者复用（它们不走 HTTP），
    //      所以真正的抢票逻辑在 ReservationOrderService，Controller 只做协议转换。
    public Result<String> submitReservation(@Valid @RequestBody ReservationSubmitDTO dto) {
        // 【这行代码在干嘛】从 UserContext（ThreadLocal）里取当前登录用户 ID。
    //   ① 身份是 AuthInterceptor 解析 JWT 后写进去的，Controller 不需要再解析一次 token；
    //   ② 这个方法内部调的是 requireUserId() —— 取不到就抛 401，保证「抢票必须登录」；
    //      与之对应的 getUserId() 会返回 null，用于「登录可选」的接口（如场次详情）。
        Long userId = currentUserId();

        log.info("[抢票请求] userId={}, sessionId={}, ticketTypeId={}, quantity={}, requestId={}",
                userId, dto.getSessionId(), dto.getTicketTypeId(),
                dto.getQuantity(), dto.getRequestId());

        // 【这行代码在干嘛】把请求转交给 Service 执行抢票主链路，返回订单号。
    //   参数里的 dto.getRequestId() 是客户端生成的幂等号 —— 它一路传到 Redis 幂等键和 DB 的 uk_request_id，
    //   是「防重复下单」的关键凭证。所以前端必须在【首次点击时生成一次并复用】，重试不能换新值，否则幂等失效。
        String orderNo = reservationOrderService.submitReservation(
                userId,
                dto.getSessionId(),
                dto.getTicketTypeId(),
                dto.getQuantity(),
                dto.getRequestId());

        // 【这行代码在干嘛】返回统一响应体：code=0 表示成功，data 是订单号，并带一句自定义提示文案。
    //   ① 为什么统一用 Result 包装：前端只需写一次拦截器（判断 code===0）就能处理所有接口的成功/失败；
    //   ② 为什么把「15 分钟」写在文案里：这个时限来自配置 pay-timeout-minutes，
    //      放在提示里能减少用户「不知道什么时候过期」的咨询。
        return Result.ok(orderNo, "预约成功，请在 15 分钟内完成支付");
    }

    /**
     * <b>Sentinel 限流处理函数</b>。
     *
     * <p>⚠️ 签名必须与 {@link #submitReservation} <b>完全一致</b>，
     * 并在末尾多一个 {@code BlockException} 参数。</p>
     *
     * <p>参数 {@code dto} 用不上，但<b>必须保留</b> —— 删掉会导致签名不匹配，
     * 触发限流时报 {@code NoSuchMethodException}。</p>
     *
     * @param dto   原方法参数（保留以满足签名要求）
     * @param ex    Sentinel 抛出的 BlockException
     * @return 限流响应
     */
    // 【这个方法在干嘛】Sentinel 的限流兜底方法：请求被限流时，由它来生成返回值（而不是抛异常）。
    //   ① 签名有硬要求：参数必须与原方法【完全一致】，末尾多一个 BlockException ——
    //      签名对不上会报 NoSuchMethodException，而且是运行到限流那一刻才暴露，所以这里刻意声明成 static 并保留全部参数。
    //   ② 返回码用 429（TOO_MANY_REQUESTS），让前端能识别「是限流」而不是「系统错误」，从而提示「稍后重试」。
    public static Result<String> submitBlockHandler(ReservationSubmitDTO dto, BlockException ex) {
        log.warn("[Sentinel限流] 抢票接口被限流: resource={}, rule={}",
                ex.getRule() == null ? "unknown" : ex.getRule().getResource(),
                ex.getClass().getSimpleName());
        return Result.fail(ResultCode.TOO_MANY_REQUESTS, "当前抢票人数过多，请稍后重试");
    }

    // ==================================================================================
    //  二、订单查询与操作
    // ==================================================================================

    /**
     * 查询订单详情。
     *
     * @param orderNo 订单号
     * @return 订单详情
     */
    @Operation(summary = "订单详情", description = "查询预约单详情，含状态、倒计时、可执行操作")
    @GetMapping("/detail/{orderNo}")
    public Result<ReservationOrderVO> getOrderDetail(
            @Parameter(description = "订单号", required = true)
            @PathVariable String orderNo) {

        ReservationOrderVO vo = reservationOrderService.getOrderDetail(currentUserId(), orderNo);
        return Result.ok(vo);
    }

    /**
     * 分页查询「我的预约」。
     *
     * @param query 查询条件
     * @return 订单分页结果
     */
    @Operation(summary = "我的预约", description = "分页查询当前用户的预约单列表")
    @GetMapping("/my")
    public Result<PageResult<ReservationOrderVO>> myOrders(@Valid ReservationQueryDTO query) {
        // ⚠️ userId 来自 JWT，不是 query 里的 —— 防水平越权
        PageResult<ReservationOrderVO> page =
                reservationOrderService.pageMyOrders(currentUserId(), query);
        return Result.ok(page);
    }

    /**
     * 取消预约。
     *
     * @param orderNo 订单号
     * @return 操作结果
     */
    @Operation(summary = "取消预约", description = "取消未支付的预约单，库存与限购额度会立即释放")
    @PostMapping("/cancel/{orderNo}")
    public Result<Void> cancelReservation(
            @Parameter(description = "订单号", required = true)
            @PathVariable String orderNo) {

        reservationOrderService.cancelReservation(currentUserId(), orderNo);
        return Result.ok(null, "已取消预约");
    }

    // ==================================================================================
    //  三、支付
    // ==================================================================================

    /**
     * 发起支付。
     *
     * @param orderNo 订单号
     * @param channel 支付渠道（1 微信 / 2 支付宝 / 3 模拟）
     * @return 我方支付单号
     */
    @Operation(summary = "发起支付", description = "发起支付，返回我方支付单号。学习项目使用模拟支付渠道")
    @PostMapping("/pay/{orderNo}")
    public Result<String> createPayment(
            @Parameter(description = "订单号", required = true)
            @PathVariable String orderNo,
            @Parameter(description = "支付渠道：1微信 2支付宝 3模拟支付")
            @RequestParam(required = false, defaultValue = "3") Integer channel) {

        String outTradeNo = reservationOrderService.createPayment(currentUserId(), orderNo, channel);
        return Result.ok(outTradeNo, "支付已发起");
    }

    /**
     * <b>模拟支付成功</b>（学习项目专用，模拟渠道回调）。
     *
     * <p><b>⚠️ 生产环境必须关闭</b>（{@code biz.reservation.mock-payment-enabled=false}），
     * 否则任何人都能「免费」把订单改成已支付。</p>
     *
     * <p><b>为什么模拟支付的技术价值与真实对接等价</b>：
     * 它走的是<b>完全相同</b>的代码路径（{@code OrderPaymentService#handlePaymentCallback}），
     * 覆盖了「幂等、金额校验、状态流转」三个核心技术点。
     * 真实对接只是多一个「验签」步骤。</p>
     *
     * @param outTradeNo 我方支付单号
     * @return 操作结果
     */
    @Operation(summary = "模拟支付成功",
            description = "⚠️ 学习项目专用。模拟支付渠道的回调，把订单置为已支付。"
                    + "生产环境必须通过 biz.reservation.mock-payment-enabled=false 关闭")
    // 【这个接口在干嘛】模拟支付渠道的回调（学习项目专用）。
    //   ① ⚠️ 生产环境必须关闭：它由配置项 biz.reservation.mock-payment-enabled 控制，
    //      否则任何人都能调用它「免费」把订单改成已支付；
    //   ② 它的技术价值在于：最终调用的是与真实回调【完全相同】的 OrderPaymentService.handlePaymentCallback，
    //      所以幂等、金额校验、状态流转这些关键逻辑都被真实覆盖了，模拟的只是「渠道验签」那一步。
    @PostMapping("/mock-pay/{outTradeNo}")
    public Result<Void> mockPaySuccess(
            @Parameter(description = "我方支付单号", required = true)
            @PathVariable String outTradeNo) {

        reservationOrderService.mockPaySuccess(outTradeNo);
        return Result.ok(null, "支付成功");
    }

    // ==================================================================================
    //  四、候补队列
    // ==================================================================================

    /**
     * 加入候补队列。
     *
     * @param sessionId    场次 ID
     * @param ticketTypeId 票种 ID
     * @return 候补信息（含排队位次）
     */
    @Operation(summary = "加入候补",
            description = "场次售罄后加入候补队列。有人取消时系统会按排队顺序自动递补并通知")
    // 【这行注解在干嘛】候补接口的限流：按用户每秒最多 3 次（比抢票更严）。
    //   ① 为什么候补要比抢票更严：候补队列本身是低频操作，用户狂点只会让队列频繁增删、放大 Redis 压力；
    //   ② 限流阈值按接口配置（@RateLimit 的 limit 属性）而不是全局一个值 ——
    //      不同接口的业务重要性不同，一刀切要么管不住要么误伤。
    @RateLimit(key = "waitlist:join", limit = 3, window = 1,
            dimension = RateLimit.Dimension.USER)
    @PostMapping("/waitlist/join")
    public Result<WaitlistVO> joinWaitlist(
            @Parameter(description = "场次ID", required = true) @RequestParam Long sessionId,
            @Parameter(description = "票种ID", required = true) @RequestParam Long ticketTypeId) {

        WaitlistVO vo = waitlistService.joinWaitlist(currentUserId(), sessionId, ticketTypeId);
        return Result.ok(vo, "已加入候补队列");
    }

    /**
     * 退出候补队列。
     *
     * @param sessionId    场次 ID
     * @param ticketTypeId 票种 ID
     * @return 操作结果
     */
    @Operation(summary = "退出候补", description = "主动退出候补队列")
    @PostMapping("/waitlist/quit")
    public Result<Void> quitWaitlist(
            @Parameter(description = "场次ID", required = true) @RequestParam Long sessionId,
            @Parameter(description = "票种ID", required = true) @RequestParam Long ticketTypeId) {

        waitlistService.quitWaitlist(currentUserId(), sessionId, ticketTypeId);
        return Result.ok(null, "已退出候补队列");
    }

    /**
     * 查询候补状态。
     *
     * @param sessionId    场次 ID
     * @param ticketTypeId 票种 ID
     * @return 候补信息（未候补时 data 为 null）
     */
    @Operation(summary = "候补状态", description = "查询当前用户在该场次的候补状态与排队位次")
    @GetMapping("/waitlist/status")
    public Result<WaitlistVO> getWaitlistStatus(
            @Parameter(description = "场次ID", required = true) @RequestParam Long sessionId,
            @Parameter(description = "票种ID", required = true) @RequestParam Long ticketTypeId) {

        WaitlistVO vo = waitlistService.getWaitlistStatus(currentUserId(), sessionId, ticketTypeId);
        return Result.ok(vo);
    }

    // ==================================================================================
    //  私有辅助方法
    // ==================================================================================

    /**
     * 获取当前登录用户 ID。
     *
     * <p><b>⚠️ 数据来源必须是 JWT，绝不能是请求参数</b>：
     * 若从请求参数接收 {@code userId}，用户改成别人的 ID 就能操作他人订单
     * —— 这是典型的<b>水平越权漏洞</b>。</p>
     *
     * @return 当前登录用户 ID
     */
    private Long currentUserId() {
        return UserContext.requireUserId();
    }
}
