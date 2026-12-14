package vn.edu.sales.application.services;

import vn.edu.sales.application.port.out.LoginAttemptStore;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Kho đếm số lần đăng nhập sai trong bộ nhớ của một instance.
 * Dùng cho chạy đơn tiến trình (local/H2/test) và làm fallback khi Redis tạm gián đoạn.
 */
public class InMemoryLoginAttemptStore implements LoginAttemptStore {
    private static final int MAX_TRACKED_KEYS = 10_000;

    private final Clock clock;
    private final Map<String, Attempts> attempts = new ConcurrentHashMap<>();

    public InMemoryLoginAttemptStore(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock không được null");
    }

    @Override
    public OptionalLong blockedRetryAfterSeconds(String key, int maxFailures, Duration window) {
        Instant now = clock.instant();
        Attempts current = attempts.get(key);
        if (current == null) return OptionalLong.empty();
        if (current.isExpired(now, window)) {
            attempts.remove(key, current);
            return OptionalLong.empty();
        }
        if (current.failures() >= maxFailures) {
            long retryAfter = Math.max(1, Duration.between(now, current.firstFailure().plus(window)).toSeconds());
            return OptionalLong.of(retryAfter);
        }
        return OptionalLong.empty();
    }

    @Override
    public void recordFailure(String key, Duration window) {
        Instant now = clock.instant();
        if (attempts.size() >= MAX_TRACKED_KEYS) evictExpired(now, window);
        attempts.compute(key, (ignored, current) ->
                current == null || current.isExpired(now, window)
                        ? new Attempts(1, now)
                        : new Attempts(current.failures() + 1, current.firstFailure()));
    }

    @Override
    public void clear(String key) {
        attempts.remove(key);
    }

    private void evictExpired(Instant now, Duration window) {
        attempts.entrySet().removeIf(entry -> entry.getValue().isExpired(now, window));
        // Nếu vẫn đầy (bị dò hàng loạt email), bỏ bớt để bộ nhớ không tăng vô hạn.
        if (attempts.size() >= MAX_TRACKED_KEYS) attempts.clear();
    }

    private record Attempts(int failures, Instant firstFailure) {
        boolean isExpired(Instant now, Duration window) {
            return !now.isBefore(firstFailure.plus(window));
        }
    }
}
