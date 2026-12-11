package vn.edu.sales.infrastructure.persistence;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import jakarta.persistence.PersistenceException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.InvalidDataAccessApiUsageException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;
import vn.edu.sales.domain.exception.ServiceUnavailableException;

import java.util.function.Supplier;

/**
 * Bảo vệ các lời gọi xuống Database bằng Resilience4j CircuitBreaker.
 * Chỉ ghi nhận lỗi hạ tầng DB (mất kết nối, timeout, lỗi transaction hệ thống),
 * bỏ qua lỗi nghiệp vụ hoặc vi phạm ràng buộc/xung đột đồng thời.
 * Chống đếm trùng (re-entrant) khi nhiều adapter được gọi lồng nhau trong cùng một transaction.
 */
public class DatabaseCircuitBreakerGuard {
    private static final Logger log = LoggerFactory.getLogger(DatabaseCircuitBreakerGuard.class);
    private static final ThreadLocal<Boolean> ACTIVE = ThreadLocal.withInitial(() -> Boolean.FALSE);
    private static final DatabaseCircuitBreakerGuard NOOP = new DatabaseCircuitBreakerGuard(null);

    private final CircuitBreaker circuitBreaker;

    public DatabaseCircuitBreakerGuard(CircuitBreaker circuitBreaker) {
        this.circuitBreaker = circuitBreaker;
    }

    public static DatabaseCircuitBreakerGuard noop() {
        return NOOP;
    }

    public <T> T execute(Supplier<T> supplier) {
        if (circuitBreaker == null || Boolean.TRUE.equals(ACTIVE.get())) {
            return supplier.get();
        }
        ACTIVE.set(Boolean.TRUE);
        try {
            return circuitBreaker.executeSupplier(supplier);
        } catch (CallNotPermittedException open) {
            long retryAfterSeconds = retryAfterSeconds();
            log.debug("Database circuit breaker đang OPEN – từ chối nhanh (Retry-After={}s)", retryAfterSeconds);
            throw new ServiceUnavailableException(
                    "Hệ thống tạm thời gián đoạn kết nối cơ sở dữ liệu; vui lòng thử lại sau",
                    retryAfterSeconds);
        } finally {
            ACTIVE.remove();
        }
    }

    public void run(Runnable action) {
        execute(() -> {
            action.run();
            return null;
        });
    }

    /**
     * Phân loại lỗi hạ tầng DB để tính vào failure-rate của Circuit Breaker.
     * Lỗi nghiệp vụ (4xx), trùng khóa/vi phạm ràng buộc, xung đột optimistic/pessimistic lock
     * không được tính là lỗi sập DB.
     */
    public static boolean isDatabaseFailure(Throwable throwable) {
        if (throwable == null) {
            return false;
        }
        if (throwable instanceof DataIntegrityViolationException
                || throwable instanceof ObjectOptimisticLockingFailureException
                || throwable instanceof PessimisticLockingFailureException
                || throwable instanceof CannotAcquireLockException
                || throwable instanceof InvalidDataAccessApiUsageException) {
            return false;
        }
        return throwable instanceof DataAccessException
                || throwable instanceof CannotCreateTransactionException
                || throwable instanceof TransactionSystemException
                || throwable instanceof PersistenceException;
    }

    private long retryAfterSeconds() {
        if (circuitBreaker == null) {
            return 1L;
        }
        long waitMillis = circuitBreaker.getCircuitBreakerConfig()
                .getWaitIntervalFunctionInOpenState()
                .apply(1);
        return Math.max(1L, (waitMillis + 999L) / 1000L);
    }
}
