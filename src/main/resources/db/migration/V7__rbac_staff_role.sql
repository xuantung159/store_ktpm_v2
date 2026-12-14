-- Mở rộng vai trò RBAC trên bảng users để hỗ trợ thêm vai trò nhân viên vận hành (STAFF).
ALTER TABLE users
    MODIFY COLUMN role ENUM('CUSTOMER','STAFF','ADMIN') NOT NULL DEFAULT 'CUSTOMER';
