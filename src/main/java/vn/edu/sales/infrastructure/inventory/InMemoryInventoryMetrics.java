package vn.edu.sales.infrastructure.inventory;

import org.springframework.stereotype.Component;
import vn.edu.sales.application.port.out.InventoryMetrics;

import java.util.concurrent.atomic.AtomicLong;

@Component
public class InMemoryInventoryMetrics implements InventoryMetrics {
    private final AtomicLong retries = new AtomicLong();

    @Override
    public void optimisticRetry() {
        retries.incrementAndGet();
    }

    public long retryCount() {
        return retries.get();
    }
}