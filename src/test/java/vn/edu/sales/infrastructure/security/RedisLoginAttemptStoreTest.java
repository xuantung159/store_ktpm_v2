package vn.edu.sales.infrastructure.security;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import vn.edu.sales.application.services.InMemoryLoginAttemptStore;
import vn.edu.sales.application.services.LoginAttemptLimiter;
import vn.edu.sales.domain.exception.TooManyAttemptsException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class RedisLoginAttemptStoreTest {
    private static final Duration WINDOW = Duration.ofMinutes(15);

    @Test
    @SuppressWarnings("unchecked")
    void checksBlocksRecordsAndClearsViaRedis() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valueOps);
        Clock clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);

        RedisLoginAttemptStore store = new RedisLoginAttemptStore(
                redis, "store", new InMemoryLoginAttemptStore(clock), clock, Duration.ofSeconds(5));
        LoginAttemptLimiter limiter = new LoginAttemptLimiter(3, WINDOW, store);

        // Under threshold -> allowed
        when(valueOps.get("store:login_attempts:user@example.com")).thenReturn("2");
        limiter.checkAllowed("user@example.com");

        // Record failure -> executes atomic Lua script with window in ms
        limiter.recordFailure("user@example.com");
        verify(redis).execute(any(RedisScript.class), eq(List.of("store:login_attempts:user@example.com")),
                eq(String.valueOf(WINDOW.toMillis())));

        // At threshold -> blocked with Retry-After derived from Redis PTTL
        when(valueOps.get("store:login_attempts:user@example.com")).thenReturn("3");
        when(redis.getExpire("store:login_attempts:user@example.com", TimeUnit.MILLISECONDS)).thenReturn(120_500L);
        assertThatThrownBy(() -> limiter.checkAllowed("user@example.com"))
                .isInstanceOf(TooManyAttemptsException.class)
                .satisfies(ex -> assertThat(((TooManyAttemptsException) ex).retryAfterSeconds()).isEqualTo(121L));

        // Success -> deletes Redis key
        limiter.recordSuccess("user@example.com");
        verify(redis).delete("store:login_attempts:user@example.com");
    }

    @Test
    @SuppressWarnings("unchecked")
    void fallsBackToInMemoryWhenRedisIsUnavailable() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valueOps);
        when(redis.execute(any(RedisScript.class), anyList(), any()))
                .thenThrow(new RedisConnectionFailureException("Redis down"));
        Clock clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);

        RedisLoginAttemptStore store = new RedisLoginAttemptStore(
                redis, "store", new InMemoryLoginAttemptStore(clock), clock, Duration.ofSeconds(10));
        LoginAttemptLimiter limiter = new LoginAttemptLimiter(2, WINDOW, store);

        // First failure trips fallback; second failure uses in-memory without calling Redis again during cooldown.
        limiter.recordFailure("fallback@example.com");
        limiter.recordFailure("fallback@example.com");

        assertThatThrownBy(() -> limiter.checkAllowed("fallback@example.com"))
                .isInstanceOf(TooManyAttemptsException.class);
        verify(redis, times(1)).execute(any(RedisScript.class), anyList(), any());
        verify(valueOps, never()).get(any());
    }
}
