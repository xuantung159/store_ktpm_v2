package vn.edu.sales.domain.model;

import org.junit.jupiter.api.Test;
import vn.edu.sales.domain.exception.BusinessConflictException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OrderStateTest {
    @Test
    void pendingPaymentCanOnlyBePaidExpiredOrCancelled() {
        assertThat(OrderState.canTransition(OrderStatus.PENDING_PAYMENT, OrderStatus.CONFIRMED)).isTrue();
        assertThat(OrderState.canTransition(OrderStatus.PENDING_PAYMENT, OrderStatus.EXPIRED)).isTrue();
        assertThat(OrderState.canTransition(OrderStatus.PENDING_PAYMENT, OrderStatus.CANCELLED)).isTrue();
        assertThat(OrderState.canTransition(OrderStatus.PENDING_PAYMENT, OrderStatus.SHIPPING)).isFalse();
        assertThat(OrderState.canTransition(OrderStatus.PENDING_PAYMENT, OrderStatus.COMPLETED)).isFalse();
    }

    @Test
    void anOrderThatLeftPendingPaymentCanNeverExpireOrBePaidAgain() {
        assertThat(OrderState.canTransition(OrderStatus.CONFIRMED, OrderStatus.EXPIRED)).isFalse();
        assertThat(OrderState.canTransition(OrderStatus.EXPIRED, OrderStatus.CONFIRMED)).isFalse();
        assertThat(OrderState.canTransition(OrderStatus.CANCELLED, OrderStatus.EXPIRED)).isFalse();
        assertThat(OrderState.canTransition(OrderStatus.EXPIRED, OrderStatus.CANCELLED)).isFalse();
    }

    @Test
    void phaseOneTransitionsAreUnchanged() {
        assertThat(OrderState.canTransition(OrderStatus.PENDING, OrderStatus.CONFIRMED)).isTrue();
        assertThat(OrderState.canTransition(OrderStatus.PENDING, OrderStatus.CANCELLED)).isTrue();
        assertThat(OrderState.canTransition(OrderStatus.PENDING, OrderStatus.COMPLETED)).isFalse();
        assertThat(OrderState.canTransition(OrderStatus.CONFIRMED, OrderStatus.SHIPPING)).isTrue();
        assertThat(OrderState.canTransition(OrderStatus.CONFIRMED, OrderStatus.CANCELLED)).isTrue();
        assertThat(OrderState.canTransition(OrderStatus.SHIPPING, OrderStatus.COMPLETED)).isTrue();
        assertThat(OrderState.canTransition(OrderStatus.SHIPPING, OrderStatus.CANCELLED)).isFalse();
        assertThat(OrderState.canTransition(OrderStatus.COMPLETED, OrderStatus.CANCELLED)).isFalse();
    }

    @Test
    void invalidTransitionIsAConflict() {
        assertThatThrownBy(() -> OrderState.transition(OrderStatus.EXPIRED, OrderStatus.CONFIRMED))
                .isInstanceOf(BusinessConflictException.class);
        assertThat(OrderState.transition(OrderStatus.PENDING_PAYMENT, OrderStatus.CONFIRMED))
                .isEqualTo(OrderStatus.CONFIRMED);
    }
}