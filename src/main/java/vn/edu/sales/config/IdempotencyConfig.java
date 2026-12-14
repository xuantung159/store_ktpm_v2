package vn.edu.sales.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import vn.edu.sales.application.port.out.IdempotencyStore;
import vn.edu.sales.infrastructure.persistence.DatabaseCircuitBreakerGuard;
import vn.edu.sales.infrastructure.persistence.idempotency.JdbcIdempotencyStore;

@Configuration
public class IdempotencyConfig {
    /** Cờ tắt (mặc định Pha 1) -> Null Object: bộ lọc không làm gì và không đụng database. */
    @Bean
    IdempotencyStore idempotencyStore(@Value("${app.idempotency.enabled:false}") boolean enabled,
                                      JdbcTemplate jdbc, PlatformTransactionManager transactionManager,
                                      DatabaseCircuitBreakerGuard dbGuard) {
        return enabled ? new JdbcIdempotencyStore(jdbc, transactionManager, dbGuard) : IdempotencyStore.NOOP;
    }
}