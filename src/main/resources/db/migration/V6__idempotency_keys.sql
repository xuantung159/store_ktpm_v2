-- Task 2.3: khóa idempotency cho đặt đơn / checkout (lưu trong MySQL để cùng transaction với đơn hàng).
CREATE TABLE idempotency_keys (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    request_hash CHAR(64) NOT NULL,
    status ENUM('PROCESSING','COMPLETED') NOT NULL DEFAULT 'PROCESSING',
    response_status INT NULL,
    response_body MEDIUMTEXT NULL,
    expires_at TIMESTAMP(6) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT fk_idempotency_user FOREIGN KEY (user_id) REFERENCES users(id),
    CONSTRAINT uq_idempotency_user_key UNIQUE (user_id, idempotency_key),
    INDEX idx_idempotency_expires_at (expires_at)
) ENGINE=InnoDB;