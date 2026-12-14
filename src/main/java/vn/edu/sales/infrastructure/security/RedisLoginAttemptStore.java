package vn.edu.sales.infrastructure.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import vn.edu.sales.application.port.out.LoginAttemptStore;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.concurrent.TimeUnit;

/**
 * Kho đếm số lần đăng nhập sai dùng chung qua Redis cho triển khai nhiều instance API.
 * Khi Redis tạm thời gặp sự cố, tự động rơi về {@code fallback} (in-memory) trong {@code retryAfter}
 * để không chặn luồng đăng nhập hoặc làm treo request theo Redis timeout.
 */
public class RedisLoginAttemptStore implements LoginAttemptStore {
    private static final Logger log = LoggerFactory.getLogger(RedisLoginAttemptStore.class);
    private static final String FAILURE_SCRIPT_LOCATION = "redis/login_attempt_failure.lua";

    private final StringRedisTemplate redis;
    private final DefaultRedisScript<Long> failureScript = loadFailureScript();
    private final String keyPrefix;
    private final LoginAttemptStore fallback;
    private final Clock clock;
    private final long retryAfterMillis;
    private volatile long skipRedisUntilMillis;

    public RedisLoginAttemptStore(StringRedisTemplate redis, String keyPrefix, LoginAttemptStore fallback,
                                  Clock clock, Duration retryAfter) {
        this.redis = Objects.requireNonNull(redis, "redis không được null");
        this.keyPrefix = keyPrefix == null || keyPrefix.isBlank() ? "store" : keyPrefix.trim();
        this.fallback = Objects.requireNonNull(fallback, "fallback không được null");
        this.clock = Objects.requireNonNull(clock, "clock không được null");
        if (retryAfter == null || retryAfter.isNegative()) {
            throw new IllegalArgumentException("retryAfter phải >= 0");
        }
        this.retryAfterMillis = retryAfter.toMillis();
    }

    @Override
    public OptionalLong blockedRetryAfterSeconds(String key, int maxFailures, Duration window) {
        long now = clock.millis();
        if (now < skipRedisUntilMillis) {
            return fallback.blockedRetryAfterSeconds(key, maxFailures, window);
        }
        String redisKey = redisKey(key);
        try {
            String raw = redis.opsForValue().get(redisKey);
            if (raw == null) return OptionalLong.empty();
            long failures = Long.parseLong(raw);
            if (failures < maxFailures) return OptionalLong.empty();
            Long pttlMs = redis.getExpire(redisKey, TimeUnit.MILLISECONDS);
            long retryAfter = pttlMs != null && pttlMs > 0
                    ? Math.max(1L, (pttlMs + 999L) / 1000L)
                    : Math.max(1L, window.toSeconds());
            return OptionalLong.of(retryAfter);
        } catch (RuntimeException e) {
            tripFallback(now, e);
            return fallback.blockedRetryAfterSeconds(key, maxFailures, window);
        }
    }

    @Override
    public void recordFailure(String key, Duration window) {
        long now = clock.millis();
        if (now < skipRedisUntilMillis) {
            fallback.recordFailure(key, window);
            return;
        }
        try {
            redis.execute(failureScript, List.of(redisKey(key)), String.valueOf(window.toMillis()));
        } catch (RuntimeException e) {
            tripFallback(now, e);
            fallback.recordFailure(key, window);
        }
    }

    @Override
    public void clear(String key) {
        long now = clock.millis();
        fallback.clear(key);
        if (now < skipRedisUntilMillis) return;
        try {
            redis.delete(redisKey(key));
        } catch (RuntimeException e) {
            tripFallback(now, e);
        }
    }

    private String redisKey(String key) {
        return keyPrefix + ":login_attempts:" + key;
    }

    private void tripFallback(long now, RuntimeException e) {
        skipRedisUntilMillis = now + retryAfterMillis;
        log.warn("Redis login attempt limiter unavailable, falling back to in-memory for {} ms ({})",
                retryAfterMillis, e.toString());
    }

    private static DefaultRedisScript<Long> loadFailureScript() {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource(FAILURE_SCRIPT_LOCATION));
        script.setResultType(Long.class);
        script.getScriptAsString();
        return script;
    }
}
