package vn.edu.sales.config;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import vn.edu.sales.infrastructure.persistence.DatabaseCircuitBreakerGuard;

import java.util.LinkedHashMap;
import java.util.Map;

@Configuration
@EnableConfigurationProperties(CircuitBreakerProperties.class)
public class ResilienceConfig {
    public static final String PRODUCT_CACHE_BREAKER = "productCache";
    public static final String DATABASE_BREAKER = "database";

    private static final Logger log = LoggerFactory.getLogger(ResilienceConfig.class);

    @Bean
    CircuitBreakerRegistry circuitBreakerRegistry(CircuitBreakerProperties properties) {
        CircuitBreakerRegistry registry = CircuitBreakerRegistry.ofDefaults();

        CircuitBreaker productCache = registry.circuitBreaker(
                PRODUCT_CACHE_BREAKER,
                buildConfig(properties.getProductCache(), false));
        attachTransitionLogger(productCache);

        CircuitBreaker database = registry.circuitBreaker(
                DATABASE_BREAKER,
                buildConfig(properties.getDatabase(), true));
        attachTransitionLogger(database);

        return registry;
    }

    @Bean
    DatabaseCircuitBreakerGuard databaseCircuitBreakerGuard(
            CircuitBreakerRegistry registry,
            CircuitBreakerProperties properties) {
        if (!properties.getDatabase().isEnabled()) {
            return DatabaseCircuitBreakerGuard.noop();
        }
        return new DatabaseCircuitBreakerGuard(registry.circuitBreaker(DATABASE_BREAKER));
    }

    @Bean
    HealthIndicator circuitBreakersHealthIndicator(CircuitBreakerRegistry registry,
                                                   CircuitBreakerProperties properties) {
        return () -> {
            Map<String, Object> details = new LinkedHashMap<>();
            boolean databaseOpen = false;

            for (CircuitBreaker cb : registry.getAllCircuitBreakers()) {
                boolean enabled = PRODUCT_CACHE_BREAKER.equals(cb.getName())
                        ? properties.getProductCache().isEnabled()
                        : properties.getDatabase().isEnabled();
                CircuitBreaker.State state = cb.getState();
                CircuitBreaker.Metrics metrics = cb.getMetrics();
                Map<String, Object> info = new LinkedHashMap<>();
                info.put("enabled", enabled);
                info.put("state", state.name());
                info.put("failureRate", metrics.getFailureRate());
                info.put("slowCallRate", metrics.getSlowCallRate());
                info.put("bufferedCalls", metrics.getNumberOfBufferedCalls());
                info.put("failedCalls", metrics.getNumberOfFailedCalls());
                info.put("slowCalls", metrics.getNumberOfSlowCalls());
                info.put("notPermittedCalls", metrics.getNumberOfNotPermittedCalls());
                details.put(cb.getName(), info);

                if (DATABASE_BREAKER.equals(cb.getName()) && enabled && state == CircuitBreaker.State.OPEN) {
                    databaseOpen = true;
                }
            }

            // Redis cache có fallback về DB nên chỉ báo DOWN khi database breaker đang OPEN.
            return (databaseOpen ? Health.down() : Health.up())
                    .withDetails(details)
                    .build();
        };
    }

    private static CircuitBreakerConfig buildConfig(
            CircuitBreakerProperties.BreakerSettings settings,
            boolean databasePredicate) {
        CircuitBreakerConfig.Builder builder = CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(settings.getSlidingWindowSize())
                .minimumNumberOfCalls(settings.getMinimumNumberOfCalls())
                .failureRateThreshold(settings.getFailureRateThreshold())
                .slowCallRateThreshold(settings.getSlowCallRateThreshold())
                .slowCallDurationThreshold(settings.getSlowCallDurationThreshold())
                .waitDurationInOpenState(settings.getWaitDurationInOpenState())
                .permittedNumberOfCallsInHalfOpenState(settings.getPermittedNumberOfCallsInHalfOpenState())
                .automaticTransitionFromOpenToHalfOpenEnabled(true);
        if (databasePredicate) {
            builder.recordException(DatabaseCircuitBreakerGuard::isDatabaseFailure);
        }
        return builder.build();
    }

    private static void attachTransitionLogger(CircuitBreaker circuitBreaker) {
        circuitBreaker.getEventPublisher().onStateTransition(event ->
                log.warn("CircuitBreaker [{}] chuyển trạng thái: {}",
                        event.getCircuitBreakerName(),
                        event.getStateTransition()));
    }
}
