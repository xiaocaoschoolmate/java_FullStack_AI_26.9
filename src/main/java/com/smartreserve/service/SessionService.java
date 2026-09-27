package com.smartreserve.service;

import com.smartreserve.common.result.PageResult;
import com.smartreserve.dto.common.PageQuery;
import com.smartreserve.dto.session.SessionCreateDTO;
import com.smartreserve.dto.session.SessionUpdateDTO;
import com.smartreserve.entity.SessionInfo;
import com.smartreserve.entity.TicketType;
import com.smartreserve.vo.session.SessionVO;

import java.util.List;

/**
 * 场次服务接口
 *
 * <p><b>职责</b>：场次的查询、创建、发布、下架等业务操作。</p>
 *
 * <p><b>设计决策：为什么要「接口 + 实现类」而不是直接写一个 Service 类</b></p>
 * <table border="1">
 *   <tr><th>维度</th><th>只有实现类</th><th>接口 + 实现类（本项目）</th></tr>
 *   <tr><td>Spring AOP 代理</td>
 *       <td>⚠️ 只能用 CGLIB（继承代理），无法代理 final 类/方法</td>
 *       <td>✅ 可用 JDK 动态代理（基于接口），也可用 CGLIB</td></tr>
 *   <tr><td>调用方依赖</td><td>依赖具体实现，耦合紧</td>
 *       <td>依赖抽象，便于替换实现与 Mock 测试</td></tr>
 *   <tr><td>契约清晰度</td>
 *       <td>方法签名与实现混在一起</td>
 *       <td>✅ 接口即契约，一眼看清「这个服务对外提供什么能力」</td></tr>
 *   <tr><td>多实现</td>
 *       <td>❌ 不支持</td>
 *       <td>✅ 支持（如「正常实现」+「降级实现」）</td></tr>
 * </table>
 * <p>⚠️ 注意：{@code @Transactional} 标注在<b>实现类</b>而非接口上。
 * 虽然标在接口上也能工作（Spring 会读取接口注解），
 * 但《阿里巴巴Java开发手册》要求标在实现类上，因为这样更直观、且避免代理模式差异带来的困惑。</p>
 *
 * <p><b>涉及知识点</b>：</p>
 * <ul>
 *   <li><b>Service 层不应返回 Entity</b>：对外（Controller）应返回 VO，
 *       避免数据库模型泄漏到接口层。⚠️ 但 Service 之间的内部调用可以传 Entity
 *       （避免无意义的转换开销）。</li>
 *   <li><b>Service 方法命名规范</b>：查询用 {@code get/list/page/count}，
 *       写入用 {@code create/update/delete}，
 *       业务动作用动词短语（{@code publish}/{@code offline}）。</li>
 * </ul>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
public interface SessionService {

    /**
     * 分页查询场次列表（C端）。
     *
     * @param category 类目（可空）
     * @param pageQuery 分页参数
     * @return 场次分页结果
     */
    PageResult<SessionVO> pageSessions(Integer category, PageQuery pageQuery);

    /**
     * 查询场次详情（含票种与实时库存）。
     *
     * @param sessionId 场次 ID
     * @param userId    当前用户 ID（用于判断限购额度，可为 null 表示未登录）
     * @return 场次详情 VO
     */
    SessionVO getSessionDetail(Long sessionId, Long userId);

    /**
     * 创建场次（运营端）。
     *
     * @param dto    创建参数
     * @param opsUserId 操作人 ID
     * @return 新场次 ID
     */
    Long createSession(SessionCreateDTO dto, Long opsUserId);

    /**
     * 发布场次（草稿/待发布 → 已发布）。
     *
     * @param sessionId 场次 ID
     * @param opsUserId 操作人 ID
     */
    void publishSession(Long sessionId, Long opsUserId);

    /**
     * 下架场次（→ 已下架）。
     *
     * <p>⚠️ 逻辑下架，不物理删除：已产生的订单仍需继续走完流程。</p>
     *
     * @param sessionId 场次 ID
     * @param reason    下架原因
     * @param opsUserId 操作人 ID
     */
    void offlineSession(Long sessionId, String reason, Long opsUserId);

    /**
     * 查询场次下的票种列表（内部调用）。
     *
     * @param sessionId 场次 ID
     * @return 票种列表
     */
    List<TicketType> listTicketTypes(Long sessionId);

    /**
     * 获取场次实体（内部调用，供其他 Service 使用）。
     *
     * @param sessionId 场次 ID
     * @return 场次实体
     */
    SessionInfo getSessionEntity(Long sessionId);

    // ==================================================================================
    //  运营端 CRUD
    // ==================================================================================

    /**
     * 分页查询场次（运营端）。
     *
     * <p>与 C 端的区别：<b>运营端能看到所有状态的场次</b>
     * （包括草稿、待发布、已下架），且支持按状态筛选。</p>
     *
     * @param status    状态筛选（可空）
     * @param category  类目筛选（可空）
     * @param pageQuery 分页参数
     * @return 场次分页结果
     */
    PageResult<SessionVO> pageAdminSessions(Integer status, Integer category, PageQuery pageQuery);

    /**
     * 更新场次（运营端）。
     *
     * <p>⚠️ <b>可更新字段是受限的</b>（见 {@code SessionUpdateDTO} 的说明）：
     * 库存与状态<b>不在</b>可更新范围内 ——
     * 库存由 Redis 管理、状态必须走状态机，都不能直接改。</p>
     *
     * @param dto       更新参数（含乐观锁 version）
     * @param opsUserId 操作人 ID
     */
    void updateSession(SessionUpdateDTO dto, Long opsUserId);

    /**
     * 删除场次（运营端，<b>逻辑删除</b>）。
     *
     * <p>⚠️ <b>已产生订单的场次不允许删除</b>：
     * 订单是财务凭证，删掉场次会让历史订单变成孤儿数据。
     * 有订单时应改为「下架」而非「删除」。</p>
     *
     * @param sessionId 场次 ID
     * @param opsUserId 操作人 ID
     */
    void deleteSession(Long sessionId, Long opsUserId);
}
