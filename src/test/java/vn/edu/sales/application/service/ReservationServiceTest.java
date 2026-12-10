package vn.edu.sales.application.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vn.edu.sales.application.port.out.OrderRepository;
import vn.edu.sales.application.port.out.ReservationStore;
import vn.edu.sales.application.port.out.TransactionRunner;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.application.services.OrderService;
import vn.edu.sales.application.services.ReservationService;
import vn.edu.sales.domain.exception.BusinessConflictException;
import vn.edu.sales.domain.model.Order;
import vn.edu.sales.domain.model.OrderItem;
import vn.edu.sales.domain.model.OrderStatus;
import vn.edu.sales.domain.model.Role;
import vn.edu.sales.domain.model.User;
import vn.edu.sales.domain.model.UserStatus;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ReservationServiceTest {
    private static final Instant NOW = Instant.parse("2026-12-09T00:00:00Z");

    private final OrderRepository orders = mock(OrderRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final ReservationStore store = mock(ReservationStore.class);
    private final OrderService orderService = mock(OrderService.class);
    private ReservationService service;

    @BeforeEach
    void setUp() {
        service = build(true);
        when(users.findByEmail("customer@example.com")).thenReturn(Optional.of(
                new User(3L, "customer@example.com", "hash", "Customer", Role.CUSTOMER, UserStatus.ACTIVE, null)));
        when(orders.save(any(Order.class))).thenAnswer(call -> call.getArgument(0));
    }

    private ReservationService build(boolean enabled) {
        TransactionRunner transactions = new TransactionRunner() {
            @Override
            public <T> T execute(Supplier<T> work) {
                return work.get();
            }
        };
        return new ReservationService(enabled, 100, store, orders, users, orderService, transactions,
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private Order order(OrderStatus status) {
        return new Order(21L, "ORD-21", 3L, "Người nhận", "0901234567", "Hà Nội", status, null, null, null,
                List.of(new OrderItem(1L, 11L, "Bàn phím", new BigDecimal("125.50"), 2, null)));
    }

    private ReservationStore.Reservation reservation(long id, long orderId, String status, Instant expiresAt) {
        return new ReservationStore.Reservation(id, orderId, 11L, 2, status, expiresAt);
    }

    @Test
    void mockPayConfirmsOrderWhenReservationIsStillValid() {
        when(store.lockByOrderId(21L)).thenReturn(List.of(
                reservation(1L, 21L, ReservationStore.ACTIVE, NOW.plusSeconds(300))));
        when(orders.findByIdForUpdate(21L)).thenReturn(Optional.of(order(OrderStatus.PENDING_PAYMENT)));

        Order result = service.mockPay("customer@example.com", 21L);

        assertThat(result.status()).isEqualTo(OrderStatus.CONFIRMED);
        verify(store).markConsumed(21L);
    }

    @Test
    void mockPayIsRejectedOnceTheReservationHasExpired() {
        when(store.lockByOrderId(21L)).thenReturn(List.of(
                reservation(1L, 21L, ReservationStore.ACTIVE, NOW.minusSeconds(1))));
        when(orders.findByIdForUpdate(21L)).thenReturn(Optional.of(order(OrderStatus.PENDING_PAYMENT)));

        assertThatThrownBy(() -> service.mockPay("customer@example.com", 21L))
                .isInstanceOf(BusinessConflictException.class);

        verify(orders, never()).save(any(Order.class));
        verify(store, never()).markConsumed(any());
    }

    @Test
    void mockPayIsRejectedWhenTheOrderAlreadyExpiredOrWasCancelled() {
        when(store.lockByOrderId(21L)).thenReturn(List.of(
                reservation(1L, 21L, ReservationStore.RELEASED, NOW.minusSeconds(60))));
        for (OrderStatus status : List.of(OrderStatus.EXPIRED, OrderStatus.CANCELLED, OrderStatus.CONFIRMED)) {
            when(orders.findByIdForUpdate(21L)).thenReturn(Optional.of(order(status)));
            assertThatThrownBy(() -> service.mockPay("customer@example.com", 21L))
                    .isInstanceOf(BusinessConflictException.class);
        }
        verify(orders, never()).save(any(Order.class));
    }

    @Test
    void mockPayDoesNothingWhenFeatureIsDisabled() {
        ReservationService disabled = build(false);

        assertThatThrownBy(() -> disabled.mockPay("customer@example.com", 21L))
                .isInstanceOf(BusinessConflictException.class);
        assertThat(disabled.expireDue()).isZero();

        verifyNoInteractions(store, orders);
    }

    @Test
    void expireDueReleasesEachOrderOnceAndMarksAllReservationsReleased() {
        when(store.lockExpired(NOW, 100)).thenReturn(List.of(
                reservation(1L, 21L, ReservationStore.ACTIVE, NOW.minusSeconds(10)),
                reservation(2L, 21L, ReservationStore.ACTIVE, NOW.minusSeconds(10)),
                reservation(3L, 22L, ReservationStore.ACTIVE, NOW.minusSeconds(5))));

        int processed = service.expireDue();

        assertThat(processed).isEqualTo(3);
        verify(orderService, times(1)).expirePendingPayment(21L);
        verify(orderService, times(1)).expirePendingPayment(22L);
        verify(store).markReleased(eq(List.of(1L, 2L, 3L)), eq(NOW));
    }

    @Test
    void expireDueWithNothingDueTouchesNothingElse() {
        when(store.lockExpired(NOW, 100)).thenReturn(List.of());

        assertThat(service.expireDue()).isZero();

        verifyNoInteractions(orderService);
        verify(store, never()).markReleased(anyList(), any());
    }
}