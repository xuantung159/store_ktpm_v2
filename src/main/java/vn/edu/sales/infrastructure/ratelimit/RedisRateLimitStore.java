package vn.edu.sales.infrastructure.ratelimit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import vn.edu.sales.application.port.out.RateLimitStore;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * Token buckets shared by every API instance through Redis. The refill-and-consume step is one Lua
 * script (see redis/token_bucket.lua), so concurrent requests on different instances cannot
 * both spend the same token.
 *
 * <p>When Redis fails, requests are served by {@code fallback} (per-instance limits) and Redis is
 * not called again for {@code retryAfter}. A Redis outage therefore neither blocks users nor makes every
 * request wait for the Redis timeout.
 */
public class RedisRateLimitStore implements RateLimitStore {
    private static final Logger log = LoggerFactory.getLogger(RedisRateLimitStore.class);
    private static final String SCRIPT_LOCATION = "redis/token_bucket.lua";

    private final StringRedisTemplate redis;
    @SuppressWarnings("rawtypes")
    private final DefaultRedisScript<List> script = loadScript();
    private final String keyPrefix;
    private final RateLimitStore fallback;
    private final Clock clock;
    private final long retryAfterMillis;
    private volatile long skipRedisUntilMillis;

    public RedisRateLimitStore(StringRedisTemplate redis, String keyPrefix, RateLimitStore fallback,
                               Clock clock, Duration retryAfter) {
        this.redis = Objects.requireNonNull(redis);
        this.keyPrefix = keyPrefix == null || keyPrefix.isBlank() ? "store" : keyPrefix.trim();
        this.fallback = Objects.requireNonNull(fallback);
        this.clock = Objects.requireNonNull(clock);
        if (retryAfter == null || retryAfter.isNegative()) throw new IllegalArgumentException("retryAfter must be >= 0");
        this.retryAfterMillis = retryAfter.toMillis();
    }

    @Override
    public Decision tryConsume(String key, Policy policy) {
        long now = clock.millis();
        if (now < skipRedisUntilMillis) return fallback.tryConsume(key, policy);
        try {
            return consumeInRedis(key, policy);
        } catch (RuntimeException e) {
            skipRedisUntilMillis = now + retryAfterMillis;
            log.warn("Redis rate limiter unavailable, using per-instance limits for {} ms ({})",
                    retryAfterMillis, e.toString());
            return fallback.tryConsume(key, policy);
        }
    }

    private Decision consumeInRedis(String key, Policy policy) {
        List<?> reply = redis.execute(script, List.of(keyPrefix + ":rl:" + key),
                String.valueOf(policy.capacity()), String.valueOf(policy.refillTokens()),
                String.valueOf(policy.refillPeriodMillis()), "1");
        if (reply == null || reply.size() < 3)
            throw new IllegalStateException("Unexpected token bucket reply: " + reply);
        boolean allowed = number(reply.get(0)) == 1;
        long remaining = number(reply.get(1));
        long retryAfter = number(reply.get(2));
        return allowed ? new Decision(true, remaining, 0) : Decision.denied(retryAfter);
    }

    private static long number(Object value) {
        if (value instanceof Number number) return number.longValue();
        throw new IllegalStateException("Token bucket reply contains a non-number: " + value);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static DefaultRedisScript<List> loadScript() {
        DefaultRedisScript<List> loaded = new DefaultRedisScript<>();
        loaded.setLocation(new ClassPathResource(SCRIPT_LOCATION));
        loaded.setResultType(List.class);
        loaded.getScriptAsString();
        return loaded;
    }
}