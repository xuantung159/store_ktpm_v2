package vn.edu.sales.config;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import vn.edu.sales.application.port.out.TokenBlacklistStore;
import vn.edu.sales.infrastructure.security.MemoryTokenBlacklistStore;
import vn.edu.sales.infrastructure.security.RedisTokenBlacklistStore;

import java.time.Clock;
import java.time.Duration;
import java.util.Locale;

@Configuration
public class TokenBlacklistConfig {
    @Bean
    TokenBlacklistStore tokenBlacklistStore(
            @Value("${app.security.token-blacklist.backend:memory}") String backend,
            ObjectProvider<StringRedisTemplate> redis,
            @Value("${app.security.token-blacklist.key-prefix:store}") String keyPrefix,
            @Value("${app.security.token-blacklist.redis-retry-after:PT5S}") Duration redisRetryAfter,
            @Value("${app.security.token-blacklist.max-memory-entries:100000}") int maxMemoryEntries) {
        Clock clock = Clock.systemUTC();
        MemoryTokenBlacklistStore memory = new MemoryTokenBlacklistStore(clock, maxMemoryEntries);
        return switch (normalize(backend)) {
            case "memory" -> memory;
            case "redis" -> new RedisTokenBlacklistStore(redis.getObject(), keyPrefix, memory, clock, redisRetryAfter);
            default -> throw new IllegalStateException(
                    "app.security.token-blacklist.backend must be 'memory' or 'redis' but was '" + backend + "'");
        };
    }

    private static String normalize(String backend) {
        return backend == null ? "" : backend.trim().toLowerCase(Locale.ROOT);
    }
}
