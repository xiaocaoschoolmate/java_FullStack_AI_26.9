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
 * 场次服务接口  场次的查询、创建、发布、下架等业务操作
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
     * <p>⚠️ <b>不含 {@code userId}</b>：{@code canReserve} 的判断只依赖
     * 「场次状态 + 售卖时间窗口 + 余票」三个条件，<b>与具体用户无关</b>；
     * 限购校验发生在下单链路（{@code submitReservation}），不在详情页。
     * 早期版本这里有个恒为 null 的 {@code userId} 死参数，已移除。</p>
     *
     * @param sessionId 场次 ID
     * @return 场次详情 VO
     */
    SessionVO getSessionDetail(Long sessionId);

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
