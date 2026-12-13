package vn.edu.sales.config;

import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.micrometer.tagged.TaggedCircuitBreakerMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.autoconfigure.metrics.MeterRegistryCustomizer;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import vn.edu.sales.application.port.out.StoreMetricsRecorder;
import vn.edu.sales.infrastructure.metrics.MicrometerStoreMetricsRecorder;

/**
 * Kết nối Micrometer/Prometheus với Resilience4j Circuit Breaker và các chỉ số nghiệp vụ của cửa hàng.
 */
@Configuration
@EnableConfigurationProperties(MonitoringProperties.class)
public class MonitoringConfig {

    @Bean
    MeterRegistryCustomizer<MeterRegistry> storeCommonMetricTags(
            @Value("${spring.application.name:single-store-service}") String applicationName,
            MonitoringProperties properties) {
        return registry -> registry.config().commonTags(
                "application", applicationName,
                "environment", properties.getEnvironment()
        );
    }

    @Bean
    MeterBinder resilience4jCircuitBreakerMeterBinder(CircuitBreakerRegistry circuitBreakerRegistry) {
        return TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(circuitBreakerRegistry);
    }

    @Bean
    StoreMetricsRecorder storeMetricsRecorder(MeterRegistry meterRegistry) {
        return new MicrometerStoreMetricsRecorder(meterRegistry);
    }
}
