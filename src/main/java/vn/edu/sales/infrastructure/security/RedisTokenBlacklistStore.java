package vn.edu.sales.infrastructure.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import vn.edu.sales.application.port.out.TokenBlacklistStore;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/**
 * Shared token blacklist backed by Redis with TTL equal to the remaining JWT lifetime.
 * Falls back to a local {@link TokenBlacklistStore} during transient Redis outages so
 * logout/revocation keeps working without blocking requests on repeated Redis timeouts.
 */
public class RedisTokenBlacklistStore implements TokenBlacklistStore {
    private static final Logger log = LoggerFactory.getLogger(RedisTokenBlacklistStore.class);

    private final StringRedisTemplate redis;
    private final String keyPrefix;
    private final TokenBlacklistStore fallback;
    private final Clock clock;
    private final long retryAfterMillis;
    private volatile long skipRedisUntilMillis;

    public RedisTokenBlacklistStore(StringRedisTemplate redis, String keyPrefix, TokenBlacklistStore fallback,
                                    Clock clock, Duration retryAfter) {
        this.redis = Objects.requireNonNull(redis);
        this.keyPrefix = keyPrefix == null || keyPrefix.isBlank() ? "store" : keyPrefix.trim();
        this.fallback = Objects.requireNonNull(fallback);
        this.clock = Objects.requireNonNull(clock);
        if (retryAfter == null || retryAfter.isNegative()) {
            throw new IllegalArgumentException("retryAfter must be >= 0");
        }
        this.retryAfterMillis = retryAfter.toMillis();
    }

    @Override
    public void blacklist(String tokenId, Instant expiresAt) {
        if (tokenId == null || tokenId.isBlank() || expiresAt == null) {
            return;
        }
        Duration ttl = Duration.between(clock.instant(), expiresAt);
        if (ttl.isZero() || ttl.isNegative()) {
            return;
        }
        if (skipRedis()) {
            fallback.blacklist(tokenId, expiresAt);
            return;
        }
        try {
            redis.opsForValue().set(key(tokenId), "1", ttl);
        } catch (RuntimeException e) {
            failed("write", e);
            fallback.blacklist(tokenId, expiresAt);
        }
    }

    @Override
    public boolean isBlacklisted(String tokenId) {
        if (tokenId == null || tokenId.isBlank()) {
            return false;
        }
        // Check local fallback first so tokens revoked during a Redis blip stay blocked even after Redis recovers.
        if (fallback.isBlacklisted(tokenId)) {
            return true;
        }
        if (skipRedis()) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(redis.hasKey(key(tokenId)));
        } catch (RuntimeException e) {
            failed("read", e);
            return false;
        }
    }

    String key(String tokenId) {
        return keyPrefix + ":auth:blacklist:" + tokenId.trim();
    }

    private boolean skipRedis() {
        return clock.millis() < skipRedisUntilMillis;
    }

    private void failed(String action, RuntimeException e) {
        skipRedisUntilMillis = clock.millis() + retryAfterMillis;
        log.warn("Redis token blacklist: {} failed, using local fallback for {} ms ({})",
                action, retryAfterMillis, e.toString());
    }
}
