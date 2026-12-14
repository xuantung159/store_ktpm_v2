package vn.edu.sales.infrastructure.persistence;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.InvalidDataAccessApiUsageException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import vn.edu.sales.application.port.out.ProductCatalogCache;
import vn.edu.sales.application.port.out.ProductRepository;
import vn.edu.sales.application.port.out.ProductSearchStrategy;
import vn.edu.sales.application.port.out.ReservationStore;
import vn.edu.sales.domain.exception.BusinessConflictException;
import vn.edu.sales.domain.exception.ResourceNotFoundException;
import vn.edu.sales.domain.exception.ServiceUnavailableException;
import vn.edu.sales.domain.model.OrderStatus;
import vn.edu.sales.domain.model.UserStatus;
import vn.edu.sales.infrastructure.inventory.AtomicInventoryDeductionStrategy;
import vn.edu.sales.infrastructure.persistence.idempotency.JdbcIdempotencyStore;
import vn.edu.sales.infrastructure.persistence.order.CriteriaOrderSearchStore;
import vn.edu.sales.infrastructure.persistence.order.OrderRepositoryAdapter;
import vn.edu.sales.infrastructure.persistence.order.SpringDataOrderRepository;
import vn.edu.sales.infrastructure.persistence.product.FullTextProductSearchStrategy;
import vn.edu.sales.infrastructure.persistence.product.LikeProductSearchStrategy;
import vn.edu.sales.infrastructure.persistence.product.SearchCountCache;
import vn.edu.sales.infrastructure.persistence.reservation.JdbcReservationStore;
import vn.edu.sales.infrastructure.persistence.user.SpringDataUserRepository;
import vn.edu.sales.infrastructure.persistence.user.UserRepositoryAdapter;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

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

    @Test
    void phase2AdaptersAndStrategiesFailFastWithoutTouchingDatabaseWhenBreakerIsOpen() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        EntityManager entityManager = mock(EntityManager.class);
        SpringDataOrderRepository orderRepo = mock(SpringDataOrderRepository.class);
        SpringDataUserRepository userRepo = mock(SpringDataUserRepository.class);
        ProductRepository productRepo = mock(ProductRepository.class);
        ProductSearchStrategy fallbackSearch = mock(ProductSearchStrategy.class);
        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        ProductCatalogCache cache = mock(ProductCatalogCache.class);
        SearchCountCache counts = new SearchCountCache(Duration.ZERO, Clock.systemUTC(), 100);

        CircuitBreaker breaker = CircuitBreaker.of("db-open-adapters", CircuitBreakerConfig.custom()
                .waitDurationInOpenState(Duration.ofMinutes(10))
                .recordException(DatabaseCircuitBreakerGuard::isDatabaseFailure)
                .build());
        breaker.transitionToOpenState();
        DatabaseCircuitBreakerGuard guard = new DatabaseCircuitBreakerGuard(breaker);

        var criteriaSearch = new CriteriaOrderSearchStore(entityManager, guard);
        assertThatThrownBy(() -> criteriaSearch.search(1L, OrderStatus.PENDING, "ORD", 0, 20))
                .isInstanceOf(ServiceUnavailableException.class);

        var orderAdapter = new OrderRepositoryAdapter(orderRepo, entityManager, guard);
        assertThatThrownBy(() -> orderAdapter.findAllByIdsWithItems(List.of(1L, 2L)))
                .isInstanceOf(ServiceUnavailableException.class);

        var userAdapter = new UserRepositoryAdapter(userRepo, guard);
        assertThatThrownBy(() -> userAdapter.updateStatus(1L, UserStatus.LOCKED, true))
                .isInstanceOf(ServiceUnavailableException.class);

        var likeSearch = new LikeProductSearchStrategy(jdbc, productRepo, counts, guard);
        assertThatThrownBy(() -> likeSearch.searchAfter("laptop", 100L, 20))
                .isInstanceOf(ServiceUnavailableException.class);

        var fullTextSearch = new FullTextProductSearchStrategy(jdbc, fallbackSearch, counts, 3, guard);
        assertThatThrownBy(() -> fullTextSearch.search("laptop", 0, 20))
                .isInstanceOf(ServiceUnavailableException.class);
        assertThatThrownBy(() -> fullTextSearch.searchAfter("laptop", 100L, 20))
                .isInstanceOf(ServiceUnavailableException.class);

        var idempotencyStore = new JdbcIdempotencyStore(jdbc, txManager, guard);
        assertThatThrownBy(() -> idempotencyStore.begin(1L, "k1", "h1", Instant.now().plusSeconds(60)))
                .isInstanceOf(ServiceUnavailableException.class);
        assertThatThrownBy(() -> idempotencyStore.complete(1L, "k1", 201, "{}", Instant.now().plusSeconds(60)))
                .isInstanceOf(ServiceUnavailableException.class);
        assertThatThrownBy(() -> idempotencyStore.abandon(1L, "k1"))
                .isInstanceOf(ServiceUnavailableException.class);
        assertThatThrownBy(() -> idempotencyStore.deleteExpired(Instant.now()))
                .isInstanceOf(ServiceUnavailableException.class);

        var reservationStore = new JdbcReservationStore(jdbc, guard);
        assertThatThrownBy(() -> reservationStore.hold(1L, List.of(new ReservationStore.Line(10L, 2)), Instant.now()))
                .isInstanceOf(ServiceUnavailableException.class);
        assertThatThrownBy(() -> reservationStore.lockByOrderId(1L))
                .isInstanceOf(ServiceUnavailableException.class);
        assertThatThrownBy(() -> reservationStore.lockExpired(Instant.now(), 10))
                .isInstanceOf(ServiceUnavailableException.class);
        assertThatThrownBy(() -> reservationStore.markConsumed(1L))
                .isInstanceOf(ServiceUnavailableException.class);
        assertThatThrownBy(() -> reservationStore.markReleased(List.of(1L), Instant.now()))
                .isInstanceOf(ServiceUnavailableException.class);

        var atomicDeduction = new AtomicInventoryDeductionStrategy(jdbc, cache, guard);
        assertThatThrownBy(() -> atomicDeduction.deduct(Map.of(1L, 2)))
                .isInstanceOf(ServiceUnavailableException.class);

        verifyNoInteractions(jdbc, entityManager, orderRepo, userRepo, productRepo, fallbackSearch, txManager, cache);
    }
}
