package vn.edu.sales.application.services;

import vn.edu.sales.application.port.out.OrderRepository;
import vn.edu.sales.application.port.out.ReservationStore;
import vn.edu.sales.application.port.out.TransactionRunner;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.domain.exception.BusinessConflictException;
import vn.edu.sales.domain.exception.ResourceNotFoundException;
import vn.edu.sales.domain.model.Order;
import vn.edu.sales.domain.model.OrderState;
import vn.edu.sales.domain.model.OrderStatus;
import vn.edu.sales.domain.model.User;
import vn.edu.sales.domain.model.UserStatus;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Thanh toán giả lập và giải phóng giữ chỗ hết hạn.
 * Thứ tự khóa luôn là: bản ghi giữ chỗ -> dòng đơn hàng -> dòng sản phẩm (pay và job cùng thứ tự,
 * hủy đơn chỉ khóa đơn -> sản phẩm), nên không tạo vòng chờ khóa giữa các luồng này.
 */
public class ReservationService {
    private final boolean enabled;
    private final int batchSize;
    private final ReservationStore store;
    private final OrderRepository orderRepository;
    private final UserRepository userRepository;
    private final OrderService orderService;
    private final TransactionRunner transactions;
    private final Clock clock;

    public ReservationService(boolean enabled, int batchSize, ReservationStore store,
                              OrderRepository orderRepository, UserRepository userRepository,
                              OrderService orderService, TransactionRunner transactions, Clock clock) {
        this.enabled = enabled;
        this.batchSize = Math.max(1, batchSize);
        this.store = store;
        this.orderRepository = orderRepository;
        this.userRepository = userRepository;
        this.orderService = orderService;
        this.transactions = transactions;
        this.clock = clock;
    }

    public int batchSize() {
        return batchSize;
    }

    /** Mock payment: PENDING_PAYMENT -> CONFIRMED nếu giữ chỗ còn hiệu lực. */
    public Order mockPay(String customerEmail, Long orderId) {
        if (!enabled) throw new BusinessConflictException("Tính năng giữ chỗ tồn kho chưa được bật");
        return transactions.execute(() -> {
            User user = userRepository.findByEmail(customerEmail.toLowerCase(Locale.ROOT))
                    .filter(found -> found.status() == UserStatus.ACTIVE)
                    .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy khách hàng"));
            List<ReservationStore.Reservation> held = store.lockByOrderId(orderId);   // khóa giữ chỗ trước
            Order order = orderRepository.findByIdForUpdate(orderId)
                    .filter(found -> found.userId().equals(user.id()))
                    .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy đơn hàng: " + orderId));
            if (order.status() != OrderStatus.PENDING_PAYMENT)
                throw new BusinessConflictException("Đơn hàng không ở trạng thái chờ thanh toán");
            Instant now = clock.instant();
            boolean valid = !held.isEmpty() && held.stream().allMatch(reservation ->
                    ReservationStore.ACTIVE.equals(reservation.status()) && reservation.expiresAt().isAfter(now));
            if (!valid) throw new BusinessConflictException("Giữ chỗ đã hết hạn hoặc không còn hiệu lực");
            store.markConsumed(orderId);
            return orderRepository.save(order.withStatus(OrderState.transition(order.status(), OrderStatus.CONFIRMED)));
        });
    }

    /** Một lô giải phóng hàng hết hạn; trả về số bản ghi giữ chỗ đã xử lý (0 = không còn gì). */
    public int expireDue() {
        if (!enabled) return 0;
        return transactions.executeReadCommitted(() -> {
            Instant now = clock.instant();
            List<ReservationStore.Reservation> due = store.lockExpired(now, batchSize);
            if (due.isEmpty()) return 0;
            Set<Long> orderIds = new LinkedHashSet<>();
            due.forEach(reservation -> orderIds.add(reservation.orderId()));
            orderIds.forEach(orderService::expirePendingPayment);
            store.markReleased(due.stream().map(ReservationStore.Reservation::id).toList(), clock.instant());
            return due.size();
        });
    }
}