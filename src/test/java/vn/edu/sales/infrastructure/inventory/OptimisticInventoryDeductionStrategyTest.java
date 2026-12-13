package vn.edu.sales.infrastructure.inventory;

import org.junit.jupiter.api.Test;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import vn.edu.sales.application.port.out.TransactionRunner;
import vn.edu.sales.domain.exception.BusinessConflictException;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OptimisticInventoryDeductionStrategyTest {
    private final InMemoryInventoryMetrics metrics = new InMemoryInventoryMetrics();
    private final TransactionRunner runner = new TransactionRunner() {
        @Override
        public <T> T execute(Supplier<T> work) {
            return work.get();
        }
    };

    private OptimisticInventoryDeductionStrategy strategy(int maxAttempts) {
        return new OptimisticInventoryDeductionStrategy(null, metrics, maxAttempts, 0);
    }

    @Test
    void retriesOnVersionConflictAndCountsRetries() {
        AtomicInteger calls = new AtomicInteger();
        String result = strategy(5).execute(runner, () -> {
            if (calls.incrementAndGet() <= 2) throw new ObjectOptimisticLockingFailureException("Product", 1L);
            return "ok";
        });
        assertThat(result).isEqualTo("ok");
        assertThat(calls.get()).isEqualTo(3);
        assertThat(metrics.retryCount()).isEqualTo(2);
    }

    @Test
    void givesUpAfterMaxAttemptsWith409Conflict() {
        AtomicInteger calls = new AtomicInteger();
        assertThatThrownBy(() -> strategy(3).execute(runner, () -> {
            calls.incrementAndGet();
            throw new ObjectOptimisticLockingFailureException("Product", 1L);
        })).isInstanceOf(BusinessConflictException.class);
        assertThat(calls.get()).isEqualTo(3);
    }
}