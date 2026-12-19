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

    @Delete("DELETE FROM hotel_booking_request WHERE expires_at < #{now} AND order_id IS NULL LIMIT 500")
    int deleteExpired(long now);
}
