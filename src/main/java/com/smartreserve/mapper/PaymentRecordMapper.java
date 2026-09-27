package com.smartreserve.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.smartreserve.entity.PaymentRecord;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 支付流水 Mapper
 *
 * <p><b>职责</b>：支付流水的持久化操作，含<b>回调幂等</b>与<b>对账查询</b>。</p>
 *
 * @author smart-reserve
 * @since 1.0.0
 */
@Mapper
public interface PaymentRecordMapper extends BaseMapper<PaymentRecord> {

    /**
     * 按我方支付单号查询流水（支付回调定位用）。
     *
     * @param outTradeNo 我方支付单号
     * @return 支付流水
     */
    @Select("""
            SELECT *
            FROM t_payment_record
            WHERE out_trade_no = #{outTradeNo}
              AND deleted = 0
            """)
    PaymentRecord selectByOutTradeNo(@Param("outTradeNo") String outTradeNo);

    /**
     * <b>支付成功回调的 CAS 更新</b>。
     *
     * <p>⚠️ 条件 {@code status = 0}（待支付）保证<b>只有第一次回调能成功更新</b>。
     * 渠道重复推送时，第二次的影响行数为 0，调用方据此判断「已处理过」，
     * 直接返回 success 给渠道，避免渠道持续重推。</p>
     *
     * <p><b>⚠️ 这是「唯一索引 + CAS」双保险中的第二层</b>：
     * 第一层是 {@code uk_out_trade_no} 唯一索引（拦截「插入重复流水」），
     * 第二层是本 CAS（拦截「更新已成功的流水」）。</p>
     *
     * @param outTradeNo     我方支付单号
     * @param channelTradeNo 渠道流水号
     * @param rawNotify      原始回调报文
     * @return 影响行数。0 表示该流水已处理过
     */
    @Update("""
            UPDATE t_payment_record
            SET status = 1,
                channel_trade_no = #{channelTradeNo},
                notify_time = NOW(),
                raw_notify = #{rawNotify},
                version = version + 1,
                update_time = NOW()
            WHERE out_trade_no = #{outTradeNo}
              AND status = 0
              AND deleted = 0
            """)
    int markPaidCas(@Param("outTradeNo") String outTradeNo,
                    @Param("channelTradeNo") String channelTradeNo,
                    @Param("rawNotify") String rawNotify);

    /**
     * <b>对账查询</b>：找出「长时间处于待支付状态」的流水。
     *
     * <p><b>为什么需要这个查询（解决什么真实问题）</b>：
     * 支付渠道的回调可能丢失（网络抖动、渠道故障、我方服务重启）。
     * 若不主动查询，订单会一直卡在「支付中」状态，
     * 用户明明付了钱却拿不到票 —— 这是最严重的用户体验事故。</p>
     *
     * <p><b>处理方式</b>：对账任务（每 2 分钟）捞出这些流水，
     * 主动调用渠道的「查询订单」接口确认真实状态，
     * 再把结果幂等地写回。</p>
     *
     * @param before 时间阈值（早于该时间创建的流水才需要查询）
     * @param limit  单批条数
     * @return 待确认的流水列表
     */
    @Select("""
            SELECT *
            FROM t_payment_record
            WHERE status = 0
              AND create_time < #{before}
              AND deleted = 0
            ORDER BY create_time ASC
            LIMIT #{limit}
            """)
    List<PaymentRecord> selectPendingForReconcile(@Param("before") LocalDateTime before,
                                                  @Param("limit") int limit);

    /**
     * 按订单号查询该订单的所有支付流水（一个订单可能多次尝试支付）。
     *
     * @param orderNo 订单号
     * @return 流水列表（按创建时间倒序）
     */
    @Select("""
            SELECT *
            FROM t_payment_record
            WHERE order_no = #{orderNo}
              AND deleted = 0
            ORDER BY create_time DESC
            """)
    List<PaymentRecord> selectByOrderNo(@Param("orderNo") String orderNo);
}
