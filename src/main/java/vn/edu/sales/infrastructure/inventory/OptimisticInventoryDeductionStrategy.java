package vn.edu.sales.infrastructure.inventory;

import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import vn.edu.sales.application.port.out.InventoryMetrics;
import vn.edu.sales.application.port.out.ProductRepository;
import vn.edu.sales.application.port.out.TransactionRunner;
import vn.edu.sales.application.services.PessimisticInventoryDeductionStrategy;
import vn.edu.sales.domain.exception.BusinessConflictException;
import vn.edu.sales.domain.model.Product;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

/** Đọc không khóa, ghi kèm kiểm tra @Version; xung đột thì thử lại cả transaction có giới hạn. */
public class OptimisticInventoryDeductionStrategy extends PessimisticInventoryDeductionStrategy {
    private final InventoryMetrics metrics;
    private final int maxAttempts;
    private final long backoffMs;

    public OptimisticInventoryDeductionStrategy(ProductRepository products, InventoryMetrics metrics,
                                                int maxAttempts, long backoffMs) {
        super(products);
        this.metrics = metrics;
        this.maxAttempts = Math.max(1, maxAttempts);
        this.backoffMs = Math.max(0, backoffMs);
    }

    @Override
    protected List<Product> load(List<Long> sortedIds) {
        return products.findAllByIds(sortedIds);
    }

    @Override
    public <T> T execute(TransactionRunner transactions, Supplier<T> work) {
        // Đã có transaction ngoài (checkout giỏ hàng): để vòng retry ngoài cùng xử lý.
        if (TransactionSynchronizationManager.isActualTransactionActive()) return transactions.execute(work);
        for (int attempt = 1; ; attempt++) {
            try {
                return transactions.execute(work);
            } catch (OptimisticLockingFailureException conflict) {
                if (attempt >= maxAttempts) {
                    throw new BusinessConflictException("Sản phẩm đang được nhiều đơn cập nhật cùng lúc; vui lòng thử lại");
                }
                metrics.optimisticRetry();
                pause(attempt);
            }
        }
    }

    private void pause(int attempt) {
        if (backoffMs == 0) return;
        long delay = Math.min(100, backoffMs << Math.min(attempt - 1, 10)) + ThreadLocalRandom.current().nextLong(backoffMs + 1);
        try {
            Thread.sleep(delay);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Bị ngắt khi chờ thử lại", interrupted);
        }
    }
}