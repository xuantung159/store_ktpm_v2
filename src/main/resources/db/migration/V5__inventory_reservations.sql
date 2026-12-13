-- Task 2.2: đơn chờ thanh toán (PENDING_PAYMENT / EXPIRED) và bảng giữ chỗ tồn kho.
ALTER TABLE orders MODIFY COLUMN status
    ENUM('PENDING','PENDING_PAYMENT','CONFIRMED','SHIPPING','COMPLETED','CANCELLED','EXPIRED')
    NOT NULL DEFAULT 'PENDING';

CREATE TABLE inventory_reservations (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    order_id BIGINT NOT NULL,
    product_id BIGINT NOT NULL,
    quantity INT NOT NULL,
    status ENUM('ACTIVE','CONSUMED','RELEASED') NOT NULL DEFAULT 'ACTIVE',
    expires_at TIMESTAMP(6) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    released_at TIMESTAMP(6) NULL,
    CONSTRAINT fk_reservations_order FOREIGN KEY (order_id) REFERENCES orders(id),
    CONSTRAINT fk_reservations_product FOREIGN KEY (product_id) REFERENCES products(id),
    CONSTRAINT chk_reservations_quantity CHECK (quantity > 0),
    CONSTRAINT uq_reservations_order_product UNIQUE (order_id, product_id),
    INDEX idx_reservations_status_expires (status, expires_at)
) ENGINE=InnoDB;