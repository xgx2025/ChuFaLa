package com.hope.chufala.mapper;

import com.hope.chufala.model.entity.PayRecord;
import org.apache.ibatis.annotations.*;

import java.math.BigDecimal;
import java.util.List;

/** 待退款清单、定时认领和渠道核对记录。 */
@Mapper
public interface HotelRefundMapper {
    record Item(String orderId, BigDecimal money, String status, int attempts, String lastOutcome) {}

    @Select("""
            SELECT p.order_id, p.money, p.status, p.refund_attempts,
                (SELECT outcome FROM hotel_refund_log l WHERE l.order_id=p.order_id ORDER BY id DESC LIMIT 1)
            FROM pay_record p WHERE p.user_id=#{userId} AND p.biz_type='hotel'
              AND p.status IN ('REFUND_REQUIRED','REFUNDED') AND p.order_id < #{before}
            ORDER BY p.order_id DESC LIMIT 20
            """)
    List<Item> listForUser(Long userId, long before);

    @Select("""
            SELECT id, order_id AS orderId, money, trade_no AS tradeNo FROM pay_record
            WHERE status='REFUND_REQUIRED' AND biz_type='hotel' AND refund_attempts < 5
              AND (refund_next_at IS NULL OR refund_next_at <= NOW()) ORDER BY id LIMIT 20
            """)
    List<PayRecord> due();

    @Update("""
            UPDATE pay_record SET refund_attempts=refund_attempts+1, refund_next_at=DATE_ADD(NOW(), INTERVAL 10 MINUTE)
            WHERE id=#{id} AND status='REFUND_REQUIRED' AND refund_attempts < 5
              AND (refund_next_at IS NULL OR refund_next_at <= NOW())
            """)
    int claim(Long id);

    @Insert("INSERT INTO hotel_refund_log(order_id,request_id,outcome) VALUES(#{orderId},#{requestId},#{outcome})")
    void recordOutcome(Long orderId, String requestId, String outcome);

    @Update("""
            UPDATE pay_record SET status='REFUNDED',refund_next_at=NULL WHERE id=#{id}
            AND trade_no=#{tradeNo} AND money=#{money} AND status='REFUND_REQUIRED'
            """)
    int markRefunded(PayRecord record);
}
