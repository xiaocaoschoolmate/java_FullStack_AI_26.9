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
 * 场次接口（C端）
 *
 * <p><b>职责</b>：对外提供场次列表与详情的查询能力。</p>
 *
 * <p><b>一、Controller 的职责边界（重要设计原则）</b></p>
 * <table border="1">
 *   <tr><th>应该做</th><th>不应该做</th></tr>
 *   <tr><td>参数接收与格式转换</td><td>❌ 业务逻辑判断（应在 Service）</td></tr>
 *   <tr><td>参数校验（{@code @Valid}）</td><td>❌ 直接操作 Mapper / 数据库</td></tr>
 *   <tr><td>调用 Service</td><td>❌ 事务控制（应在 Service）</td></tr>
 *   <tr><td>组装返回结果（{@code Result.ok()}）</td><td>❌ 复杂的对象转换（应在 VO 的静态工厂里）</td></tr>
 * </table>
 * <p><b>判断标准</b>：如果 Controller 方法超过 15 行，几乎一定有业务逻辑漏到了这一层。</p>
 *
 * <p><b>二、{@code @Validated} 与 {@code @Valid} 的区别（高频考点）</b></p>
 * <table border="1">
 *   <tr><th>注解</th><th>来源</th><th>作用范围</th><th>用在哪</th></tr>
 *   <tr><td>{@code @Valid}</td><td>JSR-303 标准</td>
 *       <td>对象属性校验 + <b>嵌套校验</b>（级联）</td>
 *       <td>方法参数（{@code @RequestBody} 前）</td></tr>
 *   <tr><td>{@code @Validated}</td><td>Spring 扩展</td>
 *       <td>支持<b>分组校验</b>；标注在类上可启用方法级参数校验</td>
 *       <td>类上（启用 {@code @Min} 等直接标在方法参数上的校验）</td></tr>
 * </table>
 * <p>本类同时使用了两个：类上 {@code @Validated} 用于让
 * {@code @RequestParam} 上的约束注解生效；方法参数上的 {@code @Valid}
 * 用于让 DTO 内部的约束生效。<b>两者缺一，对应的校验就会静默失效。</b></p>
 *
 * <p><b>三、⚠️ 路径设计要点</b></p>
 * <ul>
 *   <li>{@code /api/session/list} 与 {@code /api/session/detail/{id}} 都在
 *       JWT 白名单里（见 {@code application.yml}），因为浏览场次不需要登录。</li>
 *   <li>⚠️ 但「是否可预约」的判断需要用户身份（限购额度），
 *       所以详情接口会尝试从上下文取 userId，取不到时按未登录处理。</li>
 * </ul>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>{@code @PathVariable} vs {@code @RequestParam}</b>：
 *       前者取路径中的值（{@code /detail/{id}}），
 *       后者取查询串的值（{@code ?category=1}）。
 *       ⚠️ RESTful 风格下，「定位资源」用 PathVariable，「筛选/分页」用 RequestParam。</li>
 *   <li><b>{@code @Parameter}</b>：springdoc 注解，用于给单个参数补充文档说明。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Slf4j
@Validated
@RestController
    // 【这个路径在干嘛】C 端场次查询的两个接口：/list（分页列表）与 /detail/{id}（详情）。
    //   ① 两个接口都在 JWT 白名单里（未登录可访问）—— 预约平台必须允许游客先看有什么可约，
    //      否则用户连「要不要注册」都判断不了，会直接流失；
    //   ② 但它们不是「完全不需要身份」：登录用户进来时，详情接口会额外算他的限购额度（见下面）。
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
    // 【这个接口在干嘛】场次分页列表，支持按类目筛选（体检/疫苗/景区/考场/政务/餐饮）。
    //   ① 为什么用 @RequestParam 传 category 而不是塞进 PageQuery：category 是「业务筛选条件」，
    //      PageQuery 是「分页通用参数」——两者职责分开，PageQuery 才能被所有列表接口复用；
    //   ② 分页参数用 @Valid 触发校验（current ≥ 1、size 1~100），防止有人传 size=999999 把库拉爆。
    @GetMapping("/list")
    public Result<PageResult<SessionVO>> listSessions(
            @Parameter(description = "类目：1体检 2疫苗 3景区 4考场 5政务 6餐饮（不传表示全部）")
            @RequestParam(required = false) Integer category,
        // 【这个参数在干嘛】分页参数对象（current / size），由 @Valid 触发 JSR-380 校验。
    //   ① 注意字段名是 current 而不是 page —— 这是 MyBatis-Plus 分页插件的约定，前端也必须按 current 传；
    //   ② 校验注解写在 PageQuery 里（@Min(1) / @Max(100)），所以每个用到分页的接口都自动获得这层保护，
    //      这就是「约束跟着数据结构走」的收益 —— 不用每个接口重复写 if。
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
    // 【这个接口在干嘛】场次详情：返回票种列表 + 实时余票 + 是否可约（下单前用户看的页面）。
    //   ① 用 @PathVariable 把场次 ID 放在路径里（RESTful 风格），IDs 是资源标识而不是筛选条件；
    //   ② 返回的余票来自 Redis 预扣后的库存，而不是数据库的 sold_stock —— 后者是异步实扣、会滞后偏多，
    //      用它会显示「还有票」但其实已经被抢光了。
    @GetMapping("/detail/{sessionId}")
    public Result<SessionVO> getSessionDetail(
            @Parameter(description = "场次ID", required = true)
            @PathVariable Long sessionId) {

        // 该接口在 JWT 白名单中（未登录可访问），所以用 getUserId() 而非 requireUserId()：
        // 未登录时返回 null，服务端按「游客」处理（不判断限购额度）。
        // ⚠️ 登录态由 W1 的 AuthInterceptor 解析 JWT 后写入 UserContext。
        // 【这行代码在干嘛】取当前登录用户 ID —— 注意用的是 getUserId() 而不是 requireUserId()。
    //   ① getUserId() 未登录时返回 null（不抛异常），正好匹配这个接口「登录可选」的语义：
    //      游客能看详情，登录用户额外算「他还能买几张」；
    //   ② requireUserId() 用在必须登录的接口（抢票、取消订单），未登录直接 401 ——
    //      同一个上下文里提供两种取值方式，就是为了让「强制登录」和「登录可选」在代码上一目了然。
        Long currentUserId = UserContext.getUserId();

        SessionVO detail = sessionService.getSessionDetail(sessionId, currentUserId);
        return Result.ok(detail);
    }
}
