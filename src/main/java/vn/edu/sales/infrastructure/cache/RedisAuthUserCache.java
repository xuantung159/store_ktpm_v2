package vn.edu.sales.infrastructure.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import vn.edu.sales.application.port.out.AuthUserCache;
import vn.edu.sales.domain.model.AuthIdentity;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * Stores {@link AuthIdentity} as JSON in Redis with a short TTL. Redis is only an accelerator: any
 * failure is treated as a miss so the caller reads the database, which stays the source of truth.
 *
 * <p>After a failure, reads and writes skip Redis for {@code retryAfter} so a hanging Redis does not add its
 * timeout to every request. Evictions are always attempted because skipping one could leave a stale identity.
 */
public class RedisAuthUserCache implements AuthUserCache {
    private static final Logger log = LoggerFactory.getLogger(RedisAuthUserCache.class);

    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final String prefix;
    private final Duration ttl;
    private final Clock clock;
    private final long retryAfterMillis;
    private volatile long skipRedisUntilMillis;

    public RedisAuthUserCache(StringRedisTemplate redis, ObjectMapper json, String prefix, Duration ttl,
                              Clock clock, Duration retryAfter) {
        this.redis = Objects.requireNonNull(redis);
        this.json = Objects.requireNonNull(json);
        this.prefix = prefix == null || prefix.isBlank() ? "store" : prefix.trim();
        if (ttl == null || ttl.isZero() || ttl.isNegative()) throw new IllegalArgumentException("ttl must be > 0");
        this.ttl = ttl;
        this.clock = Objects.requireNonNull(clock);
        if (retryAfter == null || retryAfter.isNegative()) throw new IllegalArgumentException("retryAfter must be >= 0");
        this.retryAfterMillis = retryAfter.toMillis();
    }

    @Override
    public Optional<AuthIdentity> get(String email) {
        if (skipRedis()) return Optional.empty();
        try {
            String value = redis.opsForValue().get(key(email));
            return value == null ? Optional.empty() : Optional.of(json.readValue(value, AuthIdentity.class));
        } catch (Exception e) {
            // Also covers a corrupt or tampered entry: it simply counts as a miss.
            failed("read", e);
            return Optional.empty();
        }
    }

    @Override
    public void put(AuthIdentity identity) {
        if (identity == null || skipRedis()) return;
        try {
            redis.opsForValue().set(key(identity.email()), json.writeValueAsString(identity), ttl);
        } catch (Exception e) {
            failed("write", e);
        }
    }

    @Override
    public void evict(String email) {
        try {
            redis.delete(key(email));
        } catch (RuntimeException e) {
            failed("evict", e);
        }
    }

    /** The e-mail is hashed so addresses do not appear as Redis keys. */
    String key(String email) {
        String normalized = email == null ? "" : email.trim().toLowerCase(Locale.ROOT);
        return prefix + ":auth:user:" + sha256(normalized);
    }

    private boolean skipRedis() {
        return clock.millis() < skipRedisUntilMillis;
    }

    private void failed(String action, Exception e) {
        skipRedisUntilMillis = clock.millis() + retryAfterMillis;
        log.warn("Redis auth user cache: {} failed, reading the database for {} ms ({})",
                action, retryAfterMillis, e.toString());
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 is mandatory in every Java runtime.
            throw new IllegalStateException(e);
        }
    }
}