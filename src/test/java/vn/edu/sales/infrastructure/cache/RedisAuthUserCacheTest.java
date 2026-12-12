package vn.edu.sales.infrastructure.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import vn.edu.sales.domain.model.AuthIdentity;
import vn.edu.sales.domain.model.Role;
import vn.edu.sales.domain.model.UserStatus;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RedisAuthUserCacheTest {
    private final ObjectMapper json = JsonMapper.builder().findAndAddModules().build();
    private final MutableClock clock = new MutableClock();
    private final AuthIdentity alice = new AuthIdentity(7L, "alice@example.test", Role.CUSTOMER, UserStatus.ACTIVE, 3);

    @Test
    void roundTripsAnIdentityWithTtlUnderAHashedKey() {
        FakeRedis redis = new FakeRedis();
        RedisAuthUserCache cache = cache(redis.template);

        cache.put(alice);

        assertThat(cache.get("ALICE@example.test")).contains(alice);
        String key = cache.key("alice@example.test");
        assertThat(key).matches("test:auth:user:[0-9a-f]{64}");
        verify(redis.values).set(key, redis.store.get(key), Duration.ofSeconds(30));
    }

    @Test
    void storedValueHoldsNoCredentialsOrPersonalDetails() {
        FakeRedis redis = new FakeRedis();
        RedisAuthUserCache cache = cache(redis.template);

        cache.put(alice);

        assertThat(redis.store.values()).singleElement().asString()
                .doesNotContainIgnoringCase("password").doesNotContainIgnoringCase("hash")
                .contains("tokenVersion");
    }

    @Test
    void evictDeletesTheEntry() {
        FakeRedis redis = new FakeRedis();
        RedisAuthUserCache cache = cache(redis.template);
        cache.put(alice);

        cache.evict("alice@example.test");

        assertThat(cache.get("alice@example.test")).isEmpty();
    }

    @Test
    void corruptEntryCountsAsAMiss() {
        FakeRedis redis = new FakeRedis();
        RedisAuthUserCache cache = cache(redis.template);
        redis.store.put(cache.key("alice@example.test"), "{not json");
        clock.advance(Duration.ofSeconds(10));

        assertThat(cache.get("alice@example.test")).isEmpty();
    }

    @Test
    void redisFailureFallsBackSilentlyAndReadsAreSkippedUntilTheRetryTime() {
        StringRedisTemplate template = mock(StringRedisTemplate.class);
        when(template.opsForValue()).thenThrow(new RedisConnectionFailureException("down"));
        RedisAuthUserCache cache = cache(template);

        assertThat(cache.get("alice@example.test")).isEmpty();
        assertThat(cache.get("alice@example.test")).isEmpty();
        assertThatCode(() -> cache.put(alice)).doesNotThrowAnyException();
        verify(template, times(1)).opsForValue();

        clock.advance(Duration.ofSeconds(5));
        cache.get("alice@example.test");
        verify(template, times(2)).opsForValue();
    }

    @Test
    void evictionIsAttemptedEvenWhileReadsAreBeingSkipped() {
        FakeRedis redis = new FakeRedis();
        RedisAuthUserCache cache = cache(redis.template);
        when(redis.values.get(anyString())).thenThrow(new RedisConnectionFailureException("down"));
        cache.get("alice@example.test");

        cache.evict("alice@example.test");

        verify(redis.template).delete(cache.key("alice@example.test"));
    }

    @Test
    void putIsSkippedWhileRedisIsBeingAvoided() {
        FakeRedis redis = new FakeRedis();
        RedisAuthUserCache cache = cache(redis.template);
        when(redis.values.get(anyString())).thenThrow(new RedisConnectionFailureException("down"));
        cache.get("alice@example.test");

        cache.put(alice);

        verify(redis.values, never()).set(anyString(), anyString(), any(Duration.class));
    }

    private RedisAuthUserCache cache(StringRedisTemplate template) {
        return new RedisAuthUserCache(template, json, "test", Duration.ofSeconds(30), clock, Duration.ofSeconds(5));
    }

    /** Redis stand-in that supports exactly the commands the adapter uses. */
    @SuppressWarnings("unchecked")
    private static final class FakeRedis {
        final Map<String, String> store = new HashMap<>();
        final StringRedisTemplate template = mock(StringRedisTemplate.class);
        final ValueOperations<String, String> values = mock(ValueOperations.class);

        FakeRedis() {
            when(template.opsForValue()).thenReturn(values);
            when(values.get(anyString())).thenAnswer(call -> store.get(call.<String>getArgument(0)));
            org.mockito.Mockito.doAnswer(call -> store.put(call.getArgument(0), call.getArgument(1)))
                    .when(values).set(anyString(), anyString(), any(Duration.class));
            when(template.delete(anyString())).thenAnswer(call -> store.remove(call.<String>getArgument(0)) != null);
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