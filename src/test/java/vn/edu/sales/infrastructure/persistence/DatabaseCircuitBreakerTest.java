package vn.edu.sales.infrastructure.persistence;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.InvalidDataAccessApiUsageException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.transaction.CannotCreateTransactionException;
import vn.edu.sales.domain.exception.BusinessConflictException;
import vn.edu.sales.domain.exception.ResourceNotFoundException;
import vn.edu.sales.domain.exception.ServiceUnavailableException;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DatabaseCircuitBreakerTest {

    @Test
    void opensOnDatabaseFailuresAndFailsFastWithServiceUnavailable() throws Exception {
        CircuitBreaker breaker = CircuitBreaker.of("db-test", CircuitBreakerConfig.custom()
                .slidingWindowSize(4)
                .minimumNumberOfCalls(4)
                .failureRateThreshold(50.0f)
                .waitDurationInOpenState(Duration.ofMillis(80))
                .permittedNumberOfCallsInHalfOpenState(2)
                .automaticTransitionFromOpenToHalfOpenEnabled(true)
                .recordException(DatabaseCircuitBreakerGuard::isDatabaseFailure)
                .build());
        DatabaseCircuitBreakerGuard guard = new DatabaseCircuitBreakerGuard(breaker);

        AtomicInteger dbCalls = new AtomicInteger();
        for (int i = 0; i < 4; i++) {
            assertThatThrownBy(() -> guard.execute(() -> {
                dbCalls.incrementAndGet();
                throw new DataAccessResourceFailureException("MySQL connection lost");
            })).isInstanceOf(DataAccessResourceFailureException.class);
        }

        assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.OPEN);
        assertThat(dbCalls.get()).isEqualTo(4);

        // Khi OPEN, gọi tiếp sẽ fail-fast ServiceUnavailableException mà không chạm DB.
        assertThatThrownBy(() -> guard.execute(() -> {
            dbCalls.incrementAndGet();
            return "ok";
        }))
                .isInstanceOf(ServiceUnavailableException.class)
                .satisfies(ex -> assertThat(((ServiceUnavailableException) ex).retryAfterSeconds()).isGreaterThanOrEqualTo(1L));
        assertThat(dbCalls.get()).isEqualTo(4);

        // Chờ hết open state -> HALF_OPEN -> CLOSED khi DB ổn định lại.
        Thread.sleep(120);
        assertThat(guard.execute(() -> "recovered-1")).isEqualTo("recovered-1");
        assertThat(guard.execute(() -> "recovered-2")).isEqualTo("recovered-2");
        assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    void businessAndConstraintExceptionsDoNotTripDatabaseCircuitBreaker() {
        CircuitBreaker breaker = CircuitBreaker.of("db-ignore-test", CircuitBreakerConfig.custom()
                .slidingWindowSize(5)
                .minimumNumberOfCalls(5)
                .failureRateThreshold(50.0f)
                .recordException(DatabaseCircuitBreakerGuard::isDatabaseFailure)
                .build());
        DatabaseCircuitBreakerGuard guard = new DatabaseCircuitBreakerGuard(breaker);

        RuntimeException[] nonOutageExceptions = {
                new ResourceNotFoundException("not found"),
                new BusinessConflictException("conflict"),
                new DataIntegrityViolationException("duplicate key"),
                new ObjectOptimisticLockingFailureException("Product", 1L),
                new PessimisticLockingFailureException("lock timeout"),
                new InvalidDataAccessApiUsageException("bad pagination")
        };

        for (RuntimeException ex : nonOutageExceptions) {
            assertThatThrownBy(() -> guard.execute(() -> {
                throw ex;
            })).isSameAs(ex);
        }

        assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        assertThat(breaker.getMetrics().getNumberOfFailedCalls()).isZero();
    }

    @Test
    void nestedReEntrantCallsCountOnlyOnce() {
        CircuitBreaker breaker = CircuitBreaker.of("db-reentrant", CircuitBreakerConfig.custom()
                .slidingWindowSize(10)
                .minimumNumberOfCalls(5)
                .recordException(DatabaseCircuitBreakerGuard::isDatabaseFailure)
                .build());
        DatabaseCircuitBreakerGuard guard = new DatabaseCircuitBreakerGuard(breaker);

        String result = guard.execute(() -> guard.execute(() -> "nested-ok"));
        assertThat(result).isEqualTo("nested-ok");
        assertThat(breaker.getMetrics().getNumberOfBufferedCalls()).isEqualTo(1);

        assertThatThrownBy(() -> guard.execute(() -> guard.execute(() -> {
            throw new CannotCreateTransactionException("pool exhausted");
        }))).isInstanceOf(CannotCreateTransactionException.class);
        assertThat(breaker.getMetrics().getNumberOfBufferedCalls()).isEqualTo(2);
        assertThat(breaker.getMetrics().getNumberOfFailedCalls()).isEqualTo(1);
    }
}
