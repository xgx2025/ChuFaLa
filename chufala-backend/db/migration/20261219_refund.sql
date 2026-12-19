ALTER TABLE pay_record
    ADD COLUMN refund_attempts INT NOT NULL DEFAULT 0,
    ADD COLUMN refund_next_at DATETIME NULL,
    ADD INDEX idx_refund_due(status, refund_next_at, id);

CREATE TABLE hotel_refund_log (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    order_id BIGINT NOT NULL,
    request_id VARCHAR(48) NOT NULL,
    outcome VARCHAR(32) NOT NULL,
    create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    INDEX idx_refund_order (order_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
