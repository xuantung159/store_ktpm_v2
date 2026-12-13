package vn.edu.sales.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import vn.edu.sales.application.port.out.RateLimitStore;
import vn.edu.sales.application.port.out.RateLimiter;
import vn.edu.sales.application.services.TokenBucketRateLimiter;
import vn.edu.sales.infrastructure.ratelimit.MemoryRateLimitStore;
import vn.edu.sales.infrastructure.ratelimit.RateLimitFilter;
import vn.edu.sales.infrastructure.ratelimit.RedisRateLimitStore;

import java.time.Clock;
import java.time.Duration;
import java.util.Locale;

@Configuration
public class RateLimitConfig {
    private static final int MAX_TRACKED_KEYS = 100_000;

    @Bean
    RateLimitStore rateLimitStore(
            @Value("${app.rate-limit.backend:memory}") String backend,
            ObjectProvider<StringRedisTemplate> redis,
            @Value("${app.rate-limit.key-prefix:store}") String keyPrefix,
            @Value("${app.rate-limit.redis-retry-after:PT5S}") Duration redisRetryAfter) {
        Clock clock = Clock.systemUTC();
        MemoryRateLimitStore memory = new MemoryRateLimitStore(clock, MAX_TRACKED_KEYS);
        return switch (normalize(backend)) {
            case "memory" -> memory;
            case "redis" -> new RedisRateLimitStore(redis.getObject(), keyPrefix, memory, clock, redisRetryAfter);
            // A typo must not silently turn into "memory": it would invalidate a Redis experiment.
            default -> throw new IllegalStateException(
                    "app.rate-limit.backend must be 'memory' or 'redis' but was '" + backend + "'");
        };
    }

    @Bean
    RateLimiter rateLimiter(
            RateLimitStore store,
            @Value("${app.rate-limit.backend:memory}") String backend,
            @Value("${app.rate-limit.enabled:}") String enabled,
            @Value("${app.rate-limit.api.capacity:100}") int apiCapacity,
            @Value("${app.rate-limit.api.refill-tokens:50}") int apiRefillTokens,
            @Value("${app.rate-limit.api.refill-period:PT1S}") Duration apiRefillPeriod,
            @Value("${app.rate-limit.login.capacity:5}") int loginCapacity,
            @Value("${app.rate-limit.login.refill-tokens:5}") int loginRefillTokens,
            @Value("${app.rate-limit.login.refill-period:PT15M}") Duration loginRefillPeriod) {
        if (!isEnabled(backend, enabled)) return RateLimiter.ALLOW_ALL;
        return new TokenBucketRateLimiter(store,
                new RateLimitStore.Policy(apiCapacity, apiRefillTokens, apiRefillPeriod),
                new RateLimitStore.Policy(loginCapacity, loginRefillTokens, loginRefillPeriod));
    }

    @Bean
    RateLimitFilter rateLimitFilter(
            RateLimiter limiter, ObjectMapper objectMapper,
            @Value("${app.rate-limit.trust-forwarded-for:false}") boolean trustForwardedFor) {
        return new RateLimitFilter(limiter, objectMapper, trustForwardedFor);
    }

    /** The filter runs inside the Spring Security chain only; keep Boot from registering it a second time. */
    @Bean
    FilterRegistrationBean<RateLimitFilter> rateLimitFilterRegistration(RateLimitFilter filter) {
        FilterRegistrationBean<RateLimitFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }

    /** Empty means "on only for the redis backend"; true/false overrides that. */
    private static boolean isEnabled(String backend, String enabled) {
        String value = enabled == null ? "" : enabled.trim().toLowerCase(Locale.ROOT);
        return switch (value) {
            case "" -> "redis".equals(normalize(backend));
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalStateException(
                    "app.rate-limit.enabled must be empty, 'true' or 'false' but was '" + enabled + "'");
        };
    }

    private static String normalize(String backend) {
        return backend == null ? "" : backend.trim().toLowerCase(Locale.ROOT);
    }
}