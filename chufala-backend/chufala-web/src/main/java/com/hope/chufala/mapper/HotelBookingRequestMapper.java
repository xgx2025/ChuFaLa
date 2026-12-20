package com.hope.chufala.mapper;

import org.apache.ibatis.annotations.*;

/** 预订意图与结果同事务提交。重复提交等待原事务，绝不覆盖原请求。 */
@Mapper
public interface HotelBookingRequestMapper {
    record Booking(String requestHash, String draftJson, long expiresAt, String orderId) {}

    @Insert("""
            INSERT INTO hotel_booking_request(user_id, request_id, request_hash, draft_json, expires_at)
            VALUES(#{userId}, #{id}, #{hash}, #{draft}, #{expires})
            ON DUPLICATE KEY UPDATE request_id = request_id
            """)
    void claim(Long userId, String id, String hash, String draft, long expires);

    @Select("""
            SELECT request_hash AS requestHash, draft_json AS draftJson, expires_at AS expiresAt, order_id AS orderId
            FROM hotel_booking_request WHERE user_id = #{userId} AND request_id = #{id} FOR UPDATE
            """)
    Booking lock(Long userId, String id);

    @Update("""
            UPDATE hotel_booking_request SET order_id = #{orderId}, draft_json = NULL
            WHERE user_id = #{userId} AND request_id = #{id} AND order_id IS NULL
            """)
    int complete(Long userId, String id, String orderId);

    record Card(Long messageId, String summary, String orderId) {}

    @Insert("""
            INSERT INTO hotel_booking_request(user_id, request_id, request_hash, draft_json, expires_at,
                                               message_id, tool_call_id, summary_json)
            VALUES(#{user}, #{id}, #{hash}, #{draft}, #{expires}, #{message}, #{call}, #{summary})
            ON DUPLICATE KEY UPDATE request_id=request_id
            """)
    void claimCard(Long user, String id, String hash, String draft, long expires,
                   Long message, String call, String summary);

    @Select("""
            SELECT summary_json FROM hotel_booking_request
            WHERE user_id=#{user} AND message_id=#{message} AND tool_call_id=#{call} FOR UPDATE
            """)
    String lockedSummary(Long user, Long message, String call);

    @Select("""
            SELECT r.message_id AS messageId, r.summary_json AS summary, r.order_id AS orderId
            FROM hotel_booking_request r JOIN ai_message m ON m.id=r.message_id
            JOIN ai_conversation c ON c.id=m.conversation_id AND c.user_id=r.user_id
            WHERE r.user_id=#{user} AND c.id=#{conversation} AND c.is_deleted=0
            ORDER BY r.create_time, r.request_id
            """)
    java.util.List<Card> cards(Long user, Long conversation);

    @Update("""
            UPDATE hotel_booking_request SET draft_json=NULL WHERE expires_at < #{now}
            AND message_id IS NOT NULL AND draft_json IS NOT NULL LIMIT 500
            """)
    int clearExpiredCards(long now);

    @Delete("DELETE FROM hotel_booking_request WHERE message_id IS NULL AND expires_at < #{now} AND order_id IS NULL LIMIT 500")
    int deleteExpired(long now);
}
