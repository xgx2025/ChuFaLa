CREATE TABLE hotel_booking_request (
    user_id BIGINT NOT NULL,
    request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_hash CHAR(64) NOT NULL,
    draft_json TEXT NULL,
    expires_at BIGINT NOT NULL,
    order_id VARCHAR(32) NULL,
    create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (user_id, request_id),
    INDEX idx_booking_expiry (expires_at, order_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
