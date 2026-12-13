package vn.edu.sales.domain.model;

import vn.edu.sales.domain.exception.BusinessConflictException;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * Máy trạng thái của đơn hàng: toàn bộ quy tắc chuyển trạng thái nằm ở đây.
 * PENDING_PAYMENT chỉ đi tiếp được tới CONFIRMED, EXPIRED hoặc CANCELLED và mỗi đơn chỉ rời
 * PENDING_PAYMENT đúng một lần, nên không thể vừa hết hạn vừa thanh toán thành công.
 */
public final class OrderState {
    private static final Map<OrderStatus, Set<OrderStatus>> ALLOWED = new EnumMap<>(OrderStatus.class);

    static {
        ALLOWED.put(OrderStatus.PENDING, EnumSet.of(OrderStatus.CONFIRMED, OrderStatus.CANCELLED));
        ALLOWED.put(OrderStatus.PENDING_PAYMENT,
                EnumSet.of(OrderStatus.CONFIRMED, OrderStatus.EXPIRED, OrderStatus.CANCELLED));
        ALLOWED.put(OrderStatus.CONFIRMED, EnumSet.of(OrderStatus.SHIPPING, OrderStatus.CANCELLED));
        ALLOWED.put(OrderStatus.SHIPPING, EnumSet.of(OrderStatus.COMPLETED));
        ALLOWED.put(OrderStatus.COMPLETED, EnumSet.noneOf(OrderStatus.class));
        ALLOWED.put(OrderStatus.CANCELLED, EnumSet.noneOf(OrderStatus.class));
        ALLOWED.put(OrderStatus.EXPIRED, EnumSet.noneOf(OrderStatus.class));
    }

    private OrderState() {
    }

    public static boolean canTransition(OrderStatus from, OrderStatus to) {
        return ALLOWED.get(from).contains(to);
    }

    /** Trả về trạng thái mới hoặc ném BusinessConflictException (HTTP 409) nếu chuyển không hợp lệ. */
    public static OrderStatus transition(OrderStatus from, OrderStatus to) {
        if (!canTransition(from, to)) {
            throw new BusinessConflictException("Không thể chuyển trạng thái từ " + from + " sang " + to);
        }
        return to;
    }
}