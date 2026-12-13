package vn.edu.sales.application.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vn.edu.sales.application.port.out.InventoryStore;
import vn.edu.sales.application.port.out.OrderRepository;
import vn.edu.sales.application.port.out.OrderSearchStore;
import vn.edu.sales.application.port.out.ProductRepository;
import vn.edu.sales.application.port.out.ReservationStore;
import vn.edu.sales.application.port.out.TransactionRunner;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.application.services.OrderService;
import vn.edu.sales.application.services.PessimisticInventoryDeductionStrategy;
import vn.edu.sales.domain.exception.BusinessConflictException;
import vn.edu.sales.domain.model.AuthIdentity;
import vn.edu.sales.domain.model.Order;
import vn.edu.sales.domain.model.OrderItem;
import vn.edu.sales.domain.model.OrderStatus;
import vn.edu.sales.domain.model.Product;
import vn.edu.sales.domain.model.ProductStatus;
import vn.edu.sales.domain.model.Role;
import vn.edu.sales.domain.model.User;
import vn.edu.sales.domain.model.UserStatus;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class OrderServiceReservationTest {
    private static final Instant NOW = Instant.parse("2026-12-09T00:00:00Z");

    private final OrderRepository orders = mock(OrderRepository.class);
    private final ProductRepository products = mock(ProductRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final InventoryStore inventory = mock(InventoryStore.class);
    private final OrderSearchStore searches = mock(OrderSearchStore.class);
    private final ReservationStore reservations = mock(ReservationStore.class);
    private OrderService service;

    private final Product keyboard = new Product(11L, "KB-11", "Bàn phím", "",
            new BigDecimal("125.50"), 5, ProductStatus.ACTIVE, 0L);

    @BeforeEach
    void setUp() {
        TransactionRunner transactions = new TransactionRunner() {
            @Override
            public <T> T execute(Supplier<T> work) {
                return work.get();
            }
        };
        service = new OrderService(orders, products, users, transactions, inventory, searches,
                new PessimisticInventoryDeductionStrategy(products), reservations, Duration.ofMinutes(15),
                Clock.fixed(NOW, ZoneOffset.UTC));
        User customer = new User(3L, "customer@example.com", "hash", "Customer", Role.CUSTOMER, UserStatus.ACTIVE, null);
        User admin = new User(4L, "admin@example.com", "hash", "Admin", Role.ADMIN, UserStatus.ACTIVE, null);
        when(users.findByEmail("customer@example.com")).thenReturn(Optional.of(customer));
        when(users.findByEmail("admin@example.com")).thenReturn(Optional.of(admin));
        when(users.findIdentityByEmail("customer@example.com")).thenReturn(Optional.of(AuthIdentity.from(customer)));
        when(users.findIdentityByEmail("admin@example.com")).thenReturn(Optional.of(AuthIdentity.from(admin)));
        when(orders.save(any(Order.class))).thenAnswer(call -> {
            Order input = call.getArgument(0);
            return new Order(21L, input.orderCode(), input.userId(), input.recipientName(),
                    input.recipientPhone(), input.shippingAddress(), input.status(), input.totalAmount(),
                    input.createdAt(), input.updatedAt(), input.items());
        });
    }

    private Order order(OrderStatus status) {
        return new Order(21L, "ORD-21", 3L, "Người nhận", "0901234567", "Hà Nội", status, null, null, null,
                List.of(new OrderItem(1L, 11L, "Bàn phím", new BigDecimal("125.50"), 2, null)));
    }

    @Test
    void checkoutWithReservationsCreatesPendingPaymentOrderAndHoldsStock() {
        when(products.findAllByIdsForUpdate(List.of(11L))).thenReturn(List.of(keyboard));

        Order result = service.create("customer@example.com", "Người nhận", "0901234567", "Hà Nội",
                List.of(new OrderService.CreateLine(11L, 2)));

        assertThat(result.status()).isEqualTo(OrderStatus.PENDING_PAYMENT);
        verify(products).saveAll(argThat(list -> list.size() == 1 && list.getFirst().stockQuantity() == 3));
        verify(reservations).hold(eq(21L), eq(List.of(new ReservationStore.Line(11L, 2))),
                eq(NOW.plus(Duration.ofMinutes(15))));
    }

    @Test
    void expiringAPendingPaymentOrderReturnsStockAndWritesAudit() {
        when(orders.findByIdForUpdate(21L)).thenReturn(Optional.of(order(OrderStatus.PENDING_PAYMENT)));
        when(products.findAllByIdsForUpdate(List.of(11L))).thenReturn(List.of(keyboard));

        boolean expired = service.expirePendingPayment(21L);

        assertThat(expired).isTrue();
        verify(products).saveAll(argThat(list -> list.size() == 1 && list.getFirst().stockQuantity() == 7));
        verify(orders).save(argThat(saved -> saved.status() == OrderStatus.EXPIRED));
        verify(inventory).record(eq(11L), eq(21L), eq("SALE_REVERSAL"), eq(2), eq(5), eq(7), anyString(),
                eq("Hết hạn giữ chỗ"), eq(3L));
    }

    @Test
    void expiringIsSkippedWhenTheOrderWasAlreadyPaidOrCancelled() {
        for (OrderStatus status : List.of(OrderStatus.CONFIRMED, OrderStatus.CANCELLED, OrderStatus.EXPIRED)) {
            when(orders.findByIdForUpdate(21L)).thenReturn(Optional.of(order(status)));
            assertThat(service.expirePendingPayment(21L)).isFalse();
        }
        verifyNoInteractions(products, inventory);
    }

    @Test
    void customerMayCancelAPendingPaymentOrderAndStockIsReturned() {
        when(orders.findByIdForUpdate(21L)).thenReturn(Optional.of(order(OrderStatus.PENDING_PAYMENT)));
        when(products.findAllByIdsForUpdate(List.of(11L))).thenReturn(List.of(keyboard));

        Order result = service.cancelMine("customer@example.com", 21L);

        assertThat(result.status()).isEqualTo(OrderStatus.CANCELLED);
        verify(products).saveAll(argThat(list -> list.getFirst().stockQuantity() == 7));
    }

    @Test
    void adminCannotSetExpiredManually() {
        assertThatThrownBy(() -> service.changeStatus("admin@example.com", 21L, OrderStatus.EXPIRED))
                .isInstanceOf(BusinessConflictException.class);
        verifyNoInteractions(orders, products);
    }
}