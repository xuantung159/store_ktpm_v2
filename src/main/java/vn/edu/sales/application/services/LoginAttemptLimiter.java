package vn.edu.sales.application.services;

import vn.edu.sales.application.port.out.LoginAttemptStore;
import vn.edu.sales.domain.exception.TooManyAttemptsException;

import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.OptionalLong;

/**
 * Chặn tạm thời một email sau {@code maxFailures} lần đăng nhập sai liên tiếp trong {@code window}.
 * Hỗ trợ chạy đơn instance ({@link InMemoryLoginAttemptStore}) hoặc đa instance dùng chung qua Redis.
 */
public class LoginAttemptLimiter {
    private final int maxFailures;
    private final Duration window;
    private final LoginAttemptStore store;

    public LoginAttemptLimiter(int maxFailures, Duration window, Clock clock) {
        this(maxFailures, window, new InMemoryLoginAttemptStore(clock));
    }

    public LoginAttemptLimiter(int maxFailures, Duration window, LoginAttemptStore store) {
        if (maxFailures < 1) throw new IllegalArgumentException("maxFailures phải >= 1");
        if (window == null || window.isNegative() || window.isZero())
            throw new IllegalArgumentException("window phải dương");
        this.maxFailures = maxFailures;
        this.window = window;
        this.store = Objects.requireNonNull(store, "store không được null");
    }

    /** Ném lỗi nếu key đang bị chặn; gọi trước khi kiểm tra mật khẩu. */
    public void checkAllowed(String key) {
        OptionalLong retryAfter = store.blockedRetryAfterSeconds(key, maxFailures, window);
        if (retryAfter.isPresent()) {
            long seconds = retryAfter.getAsLong();
            throw new TooManyAttemptsException(
                    "Đăng nhập sai quá nhiều lần; vui lòng thử lại sau " + seconds + " giây", seconds);
        }
    }

    public void recordFailure(String key) {
        store.recordFailure(key, window);
    }

    public void recordSuccess(String key) {
        store.clear(key);
    }
}
