-- V1 đã tạo cột products.version; chỉ thêm nếu còn thiếu để migration chạy được trên mọi database.
SET @has_version = (SELECT COUNT(*) FROM information_schema.COLUMNS
                    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'products' AND COLUMN_NAME = 'version');
SET @ddl = IF(@has_version = 0, 'ALTER TABLE products ADD COLUMN version BIGINT NOT NULL DEFAULT 0', 'SELECT 1');
PREPARE add_version FROM @ddl;
EXECUTE add_version;
DEALLOCATE PREPARE add_version;