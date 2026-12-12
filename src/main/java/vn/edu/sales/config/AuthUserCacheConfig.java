package vn.edu.sales.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;
import vn.edu.sales.application.port.out.AuthUserCache;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.infrastructure.cache.CachedUserRepository;
import vn.edu.sales.infrastructure.cache.RedisAuthUserCache;
import vn.edu.sales.infrastructure.persistence.user.UserRepositoryAdapter;

import java.time.Clock;
import java.time.Duration;

/**
 * AUTH_USER_CACHE_ENABLED=false (default) registers nothing but {@link AuthUserCache#NONE}: the users
 * table is read exactly as in Phase 1. When true, the primary {@link UserRepository} becomes the cached decorator.
 */
@Configuration
public class AuthUserCacheConfig {

    @Bean
    @ConditionalOnProperty(name = "app.cache.auth-user.enabled", havingValue = "true")
    AuthUserCache redisAuthUserCache(
            StringRedisTemplate redis, ObjectMapper objectMapper,
            @Value("${app.cache.auth-user.key-prefix:store}") String prefix,
            @Value("${app.cache.auth-user.ttl:PT30S}") Duration ttl,
            @Value("${app.cache.auth-user.redis-retry-after:PT5S}") Duration redisRetryAfter) {
        return new RedisAuthUserCache(redis, objectMapper, prefix, ttl, Clock.systemUTC(), redisRetryAfter);
    }

    @Bean
    @ConditionalOnMissingBean(AuthUserCache.class)
    AuthUserCache noAuthUserCache() {
        return AuthUserCache.NONE;
    }

    @Bean
    @Primary
    @ConditionalOnProperty(name = "app.cache.auth-user.enabled", havingValue = "true")
    UserRepository cachedUserRepository(UserRepositoryAdapter adapter, AuthUserCache cache) {
        return new CachedUserRepository(adapter, cache);
    }
}