ALTER TABLE hotel_booking_request
    ADD COLUMN message_id BIGINT NULL,
    ADD COLUMN tool_call_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD COLUMN summary_json JSON NULL,
    ADD UNIQUE KEY uk_chat_call (user_id, message_id, tool_call_id);
