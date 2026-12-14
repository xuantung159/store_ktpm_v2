package vn.edu.sales.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import vn.edu.sales.application.port.out.InventoryDeductionStrategy;
import vn.edu.sales.application.port.out.InventoryMetrics;
import vn.edu.sales.application.port.out.ProductCatalogCache;
import vn.edu.sales.application.port.out.ProductRepository;
import vn.edu.sales.application.services.PessimisticInventoryDeductionStrategy;
import vn.edu.sales.infrastructure.inventory.AtomicInventoryDeductionStrategy;
import vn.edu.sales.infrastructure.inventory.OptimisticInventoryDeductionStrategy;
import vn.edu.sales.infrastructure.persistence.DatabaseCircuitBreakerGuard;

import java.util.Locale;

@Configuration
public class InventoryStrategyConfig {
    @Bean
    InventoryDeductionStrategy inventoryDeductionStrategy(
            @Value("${app.inventory.strategy:pessimistic}") String strategy,
            @Value("${app.inventory.optimistic.max-attempts:8}") int maxAttempts,
            @Value("${app.inventory.optimistic.backoff-ms:5}") long backoffMs,
            ProductRepository products, JdbcTemplate jdbc, ProductCatalogCache cache, InventoryMetrics metrics,
            DatabaseCircuitBreakerGuard dbGuard) {
        return switch (strategy.trim().toLowerCase(Locale.ROOT)) {
            case "pessimistic" -> new PessimisticInventoryDeductionStrategy(products);
            case "optimistic" -> new OptimisticInventoryDeductionStrategy(products, metrics, maxAttempts, backoffMs);
            case "atomic" -> new AtomicInventoryDeductionStrategy(jdbc, cache, dbGuard);
            default -> throw new IllegalArgumentException(
                    "INVENTORY_STRATEGY không hợp lệ: " + strategy + " (pessimistic | optimistic | atomic)");
        };
    }
}