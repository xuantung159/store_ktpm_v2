package vn.edu.sales.application.services;

import org.junit.jupiter.api.Test;
import vn.edu.sales.application.port.out.InventoryStore;
import vn.edu.sales.application.port.out.OrderRepository;
import vn.edu.sales.application.port.out.OrderSearchStore;
import vn.edu.sales.application.port.out.ProductRepository;
import vn.edu.sales.application.port.out.TransactionRunner;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.domain.model.Order;
import vn.edu.sales.domain.model.OrderItem;
import vn.edu.sales.domain.model.OrderStatus;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Task 3.2: how OrderService loads an order page according to ORDER_SEARCH_MODE. */
class OrderServiceSearchModeTest {
    private final OrderRepository orders = mock(OrderRepository.class);
    private final OrderSearchStore searches = mock(OrderSearchStore.class);
    private final Order newer = order(12L, "ORD-12");
    private final Order older = order(11L, "ORD-11");

    @Test
    void batchModeLoadsTheWholePageWithOneRepositoryCallAndKeepsTheSearchOrder() {
        when(searches.search(null, null, "", 0, 20)).thenReturn(new OrderSearchStore.Result(List.of(12L, 11L), 2));
        when(orders.findAllByIdsWithItems(List.of(12L, 11L))).thenReturn(List.of(newer, older));

        OrderService.OrderPage page = service(OrderSearchMode.BATCH).searchAll(null, "", 0, 20);

        assertThat(page.items()).containsExactly(newer, older);
        assertThat(page.totalElements()).isEqualTo(2);
        assertThat(page.totalPages()).isEqualTo(1);
        verify(orders, times(1)).findAllByIdsWithItems(List.of(12L, 11L));
        verify(orders, never()).findById(anyLong());
    }

    @Test
    void nPlusOneModeLoadsEachOrderSeparatelyLikePhase1() {
        when(searches.search(null, null, "", 0, 20)).thenReturn(new OrderSearchStore.Result(List.of(12L, 11L), 2));
        when(orders.findById(12L)).thenReturn(Optional.of(newer));
        when(orders.findById(11L)).thenReturn(Optional.of(older));

        OrderService.OrderPage page = service(OrderSearchMode.N_PLUS_ONE).searchAll(null, "", 0, 20);

        assertThat(page.items()).containsExactly(newer, older);
        verify(orders, times(2)).findById(anyLong());
        verify(orders, never()).findAllByIdsWithItems(anyList());
    }

    @Test
    void legacyConstructorKeepsPhase1Behaviour() {
        when(searches.search(null, OrderStatus.PENDING, "ORD", 0, 20))
                .thenReturn(new OrderSearchStore.Result(List.of(11L), 1));
        when(orders.findById(11L)).thenReturn(Optional.of(older));
        OrderService legacy = new OrderService(orders, mock(ProductRepository.class), mock(UserRepository.class),
                direct(), mock(InventoryStore.class), searches);

        assertThat(legacy.searchAll(OrderStatus.PENDING, " ord ", 0, 20).items()).containsExactly(older);

        verify(orders).findById(11L);
        verify(orders, never()).findAllByIdsWithItems(anyList());
    }

    @Test
    void batchModeWithNoMatchesStillReturnsAnEmptyPageWithMetadata() {
        when(searches.search(null, null, "", 3, 10)).thenReturn(new OrderSearchStore.Result(List.of(), 25));

        OrderService.OrderPage page = service(OrderSearchMode.BATCH).searchAll(null, "", 3, 10);

        assertThat(page.items()).isEmpty();
        assertThat(page.page()).isEqualTo(3);
        assertThat(page.totalElements()).isEqualTo(25);
        assertThat(page.totalPages()).isEqualTo(3);
    }

    @Test
    void invalidPaginationIsRejectedBeforeAnyQueryInBothModes() {
        for (OrderSearchMode mode : OrderSearchMode.values()) {
            for (int[] bad : new int[][]{{-1, 20}, {0, 0}, {0, 101}}) {
                org.assertj.core.api.Assertions.assertThatThrownBy(
                                () -> service(mode).searchAll(null, "", bad[0], bad[1]))
                        .isInstanceOf(IllegalArgumentException.class);
            }
        }
        org.mockito.Mockito.verifyNoInteractions(searches, orders);
    }

    private OrderService service(OrderSearchMode mode) {
        return new OrderService(orders, mock(ProductRepository.class), mock(UserRepository.class),
                direct(), mock(InventoryStore.class), searches, mode);
    }

    private static TransactionRunner direct() {
        return new TransactionRunner() {
            @Override
            public <T> T execute(Supplier<T> work) {
                return work.get();
            }
        };
    }

    private static Order order(long id, String code) {
        return new Order(id, code, 3L, "Người nhận", "0901234567", "Hà Nội", OrderStatus.PENDING,
                null, null, null,
                List.of(new OrderItem(id * 10, 11L, "Bàn phím", new BigDecimal("125.50"), 2, null)));
    }
}