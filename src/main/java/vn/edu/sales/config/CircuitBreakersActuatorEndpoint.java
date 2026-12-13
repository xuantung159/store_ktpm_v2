package vn.edu.sales.config;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Actuator endpoint đọc trạng thái và số liệu của các Circuit Breaker tại /actuator/circuitbreakers.
 */
@Component
@Endpoint(id = "circuitbreakers")
public class CircuitBreakersActuatorEndpoint {
    private final CircuitBreakerRegistry registry;
    private final CircuitBreakerProperties properties;

    public CircuitBreakersActuatorEndpoint(CircuitBreakerRegistry registry, CircuitBreakerProperties properties) {
        this.registry = registry;
        this.properties = properties;
    }

    @ReadOperation
    public Map<String, Object> circuitBreakers() {
        Map<String, Object> breakers = new LinkedHashMap<>();
        for (CircuitBreaker cb : registry.getAllCircuitBreakers()) {
            boolean enabled = ResilienceConfig.PRODUCT_CACHE_BREAKER.equals(cb.getName())
                    ? properties.getProductCache().isEnabled()
                    : properties.getDatabase().isEnabled();
            CircuitBreaker.Metrics m = cb.getMetrics();
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("enabled", enabled);
            item.put("state", cb.getState().name());
            item.put("failureRate", m.getFailureRate());
            item.put("slowCallRate", m.getSlowCallRate());
            item.put("bufferedCalls", m.getNumberOfBufferedCalls());
            item.put("successfulCalls", m.getNumberOfSuccessfulCalls());
            item.put("failedCalls", m.getNumberOfFailedCalls());
            item.put("slowCalls", m.getNumberOfSlowCalls());
            item.put("slowSuccessfulCalls", m.getNumberOfSlowSuccessfulCalls());
            item.put("slowFailedCalls", m.getNumberOfSlowFailedCalls());
            item.put("notPermittedCalls", m.getNumberOfNotPermittedCalls());
            breakers.put(cb.getName(), item);
        }
        return Map.of("circuitBreakers", breakers);
    }
}
