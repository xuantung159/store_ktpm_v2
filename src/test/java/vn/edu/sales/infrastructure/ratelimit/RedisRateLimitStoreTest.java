package vn.edu.sales.infrastructure.ratelimit;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import vn.edu.sales.application.port.out.RateLimitStore;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests with a mocked template: they check the arguments sent to Redis, the reply handling and the
 * fallback. The Lua script itself needs a real Redis (docker compose or the Kaggle runner).
 */
class RedisRateLimitStoreTest {
    private static final RateLimitStore.Policy POLICY = new RateLimitStore.Policy(5, 2, Duration.ofSeconds(1));

    private final StringRedisTemplate template = mock(StringRedisTemplate.class);
    private final MutableClock clock = new MutableClock();
    private final CountingStore fallback = new CountingStore();
    private final RedisRateLimitStore store =
            new RedisRateLimitStore(template, "test", fallback, clock, Duration.ofSeconds(5));

    @Test
    void sendsPrefixedKeyAndPolicyToTheScriptAndMapsAnAllowedReply() {
        when(redisReply()).thenReturn(List.of(1L, 4L, 0L));

        RateLimitStore.Decision decision = store.tryConsume("api:1.2.3.4", POLICY);

        assertThat(decision.allowed()).isTrue();
        assertThat(decision.remaining()).isEqualTo(4);
        verify(template).execute(any(RedisScript.class), eq(List.of("test:rl:api:1.2.3.4")),
                eq("5"), eq("2"), eq("1000"), eq("1"));
        assertThat(fallback.calls).isZero();
    }

    @Test
    void mapsADeniedReplyToRetryAfter() {
        when(redisReply()).thenReturn(List.of(0L, 0L, 1500L));

        RateLimitStore.Decision decision = store.tryConsume("login:abc", POLICY);

        assertThat(decision.allowed()).isFalse();
        assertThat(decision.retryAfterMillis()).isEqualTo(1500);
        assertThat(decision.retryAfterSeconds()).isEqualTo(2);
    }

    @Test
    void redisFailureFallsBackAndRedisIsSkippedUntilTheRetryTime() {
        when(redisReply()).thenThrow(new RedisConnectionFailureException("down"));

        assertThat(store.tryConsume("k", POLICY).allowed()).isTrue();
        assertThat(store.tryConsume("k", POLICY).allowed()).isTrue();

        assertThat(fallback.calls).isEqualTo(2);
        verify(template, times(1)).execute(any(RedisScript.class), anyList(), any(), any(), any(), any());

        clock.advance(Duration.ofSeconds(5));
        store.tryConsume("k", POLICY);

        verify(template, times(2)).execute(any(RedisScript.class), anyList(), any(), any(), any(), any());
    }

    @Test
    void malformedReplyIsTreatedAsAFailure() {
        when(redisReply()).thenReturn(List.of(1L));

        assertThat(store.tryConsume("k", POLICY).allowed()).isTrue();
        assertThat(fallback.calls).isEqualTo(1);
    }

    @Test
    void invalidRetryDurationIsRejected() {
        assertThatThrownBy(() -> new RedisRateLimitStore(template, "test", fallback, clock, Duration.ofSeconds(-1)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @SuppressWarnings("unchecked")
    private Object redisReply() {
        return template.execute(any(RedisScript.class), anyList(), any(), any(), any(), any());
    }

    private static final class CountingStore implements RateLimitStore {
        int calls;

        @Override
        public Decision tryConsume(String key, Policy policy) {
            calls++;
            return Decision.ALLOWED;
        }
    }

    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-12-01T00:00:00Z");

        void advance(Duration duration) { now = now.plus(duration); }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }

        @Override public Clock withZone(ZoneId zone) { return this; }

        @Override public Instant instant() { return now; }
    }
}