package vn.edu.sales.application.port.out;

import java.time.Duration;
import java.util.OptionalLong;

/**
 * Kho lưu trạng thái đếm số lần đăng nhập thất bại theo khóa (email đã chuẩn hóa).
 * Hỗ trợ chạy đơn instance (in-memory) hoặc đa instance dùng chung (Redis).
 */
public interface LoginAttemptStore {
    /**
     * Nếu khóa đang bị chặn vì đạt ngưỡng {@code maxFailures} trong {@code window},
     * trả về số giây cần chờ ({@code Retry-After}, tối thiểu 1). Ngược lại trả về empty.
     */
    OptionalLong blockedRetryAfterSeconds(String key, int maxFailures, Duration window);

    /** Ghi nhận thêm một lần đăng nhập sai trong cửa sổ {@code window}. */
    void recordFailure(String key, Duration window);

    /** Xóa bộ đếm sau khi đăng nhập thành công. */
    void clear(String key);
}
