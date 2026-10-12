package com.smartreserve.service;

import com.smartreserve.vo.reservation.WaitlistVO;

/**
 * 候补队列服务
 *
 * @author smart-reserve
 * @since 1.0.0
 */
public interface WaitlistService {

    /**
     * 加入候补队列。
     *
     * <p>⚠️ 前置条件：调用方已确认「库存不足」，且用户未超限购。</p>
     *
     * @param userId       用户 ID
     * @param sessionId    场次 ID
     * @param ticketTypeId 票种 ID
     * @return 候补记录 VO（含排队序号）
     */
    WaitlistVO joinWaitlist(Long userId, Long sessionId, Long ticketTypeId);

    /**
     * 退出候补队列。
     *
     * @param userId       用户 ID
     * @param sessionId    场次 ID
     * @param ticketTypeId 票种 ID
     */
    void quitWaitlist(Long userId, Long sessionId, Long ticketTypeId);

    /**
     * 查询候补状态。
     *
     * @param userId       用户 ID
     * @param sessionId    场次 ID
     * @param ticketTypeId 票种 ID
     * @return 候补记录 VO，未候补时返回 null
     */
    WaitlistVO getWaitlistStatus(Long userId, Long sessionId, Long ticketTypeId);

    /**
     * <b>递补下一位</b> —— 由库存回补事件触发（取消 / 超时 / 退款）。
     *
     * <p><b>⚠️ 本方法内部会循环递补</b>：若队首用户已被递补过、
     * 或库存预扣失败，会继续尝试下一位，直到成功或队列耗尽。</p>
     *
     * @param sessionId    场次 ID
     * @param ticketTypeId 票种 ID
     * @param quantity     本次可释放的名额数量
     * @return 递补成功的用户 ID，无人可递补时返回 null
     */
    Long promoteNext(Long sessionId, Long ticketTypeId, int quantity);

    /**
     * 处理递补超时（递补后未支付）。
     *
     * @param waitlistId 候补记录 ID
     * @return true 表示已过期并顺延下一位
     */
    boolean handlePromotionTimeout(Long waitlistId);

    /**
     * 从 DB 重建 Redis ZSet（Redis 数据丢失时使用）。
     *
     * @param sessionId    场次 ID
     * @param ticketTypeId 票种 ID
     * @return 重建的记录数
     */
    int rebuildQueueFromDb(Long sessionId, Long ticketTypeId);
}
