package vn.edu.sales.infrastructure.security;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class RedisTokenBlacklistStoreTest {
    private static final Instant START = Instant.parse("2026-06-01T00:00:00Z");

    private StringRedisTemplate redis;
    @SuppressWarnings("unchecked")
    private ValueOperations<String, String> values = mock(ValueOperations.class);
    private MutableClock clock;
    private MemoryTokenBlacklistStore fallback;
    private RedisTokenBlacklistStore store;

    @BeforeEach
    void setUp() {
        redis = mock(StringRedisTemplate.class);
        when(redis.opsForValue()).thenReturn(values);
        clock = new MutableClock(START);
        fallback = new MemoryTokenBlacklistStore(clock, 100);
        store = new RedisTokenBlacklistStore(redis, "test", fallback, clock, Duration.ofSeconds(5));
    }

    @Test
    void writesRemainingTtlAndQueriesRedisByPrefixedKey() {
        store.blacklist("jti-123", START.plusSeconds(90));

        verify(values).set("test:auth:blacklist:jti-123", "1", Duration.ofSeconds(90));
        when(redis.hasKey("test:auth:blacklist:jti-123")).thenReturn(true);
        assertThat(store.isBlacklisted("jti-123")).isTrue();
    }

    @Test
    void fallsBackToLocalMemoryWhenRedisWriteFailsAndSkipsRedisDuringRetryWindow() {
        doThrow(new RuntimeException("Redis down")).when(values).set(any(), any(), any(Duration.class));

        store.blacklist("jti-outage", START.plusSeconds(120));

        // Stored in fallback, so it is blocked immediately.
        assertThat(store.isBlacklisted("jti-outage")).isTrue();

        // Subsequent calls during the 5s retry window skip Redis without throwing.
        store.blacklist("jti-outage-2", START.plusSeconds(120));
        assertThat(store.isBlacklisted("jti-unknown")).isFalse();
        verify(values, times(1)).set(any(), any(), any(Duration.class));
        verify(redis, never()).hasKey(any());

        // After retry window, Redis is contacted again while outage-revoked token remains blocked via fallback.
        clock.advance(Duration.ofSeconds(5));
        when(redis.hasKey("test:auth:blacklist:jti-remote")).thenReturn(true);
        assertThat(store.isBlacklisted("jti-remote")).isTrue();
        assertThat(store.isBlacklisted("jti-outage")).isTrue();
    }

    @Test
    void ignoresAlreadyExpiredTokensWithoutTouchingRedis() {
        store.blacklist("jti-expired", START.minusSeconds(1));
        verifyNoInteractions(redis);
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant now) { this.now = now; }

        void advance(Duration duration) { now = now.plus(duration); }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }

        @Override public Clock withZone(ZoneId zone) { return this; }

        @Override public Instant instant() { return now; }
    }
}
