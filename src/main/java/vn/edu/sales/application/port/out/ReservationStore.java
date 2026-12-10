package vn.edu.sales.application.port.out;

import java.time.Instant;
import java.util.List;

/** Lưu các bản ghi giữ chỗ tồn kho (bảng inventory_reservations). */
public interface ReservationStore {
    record Line(Long productId, int quantity) {
    }

    record Reservation(Long id, Long orderId, Long productId, int quantity, String status, Instant expiresAt) {
    }

    String ACTIVE = "ACTIVE";
    String CONSUMED = "CONSUMED";
    String RELEASED = "RELEASED";

    void hold(Long orderId, List<Line> lines, Instant expiresAt);

    /** Khóa (FOR UPDATE) mọi bản ghi giữ chỗ của đơn. Luôn gọi TRƯỚC khi khóa dòng đơn hàng. */
    List<Reservation> lockByOrderId(Long orderId);

    /** Lấy tối đa batchSize bản ghi ACTIVE đã quá hạn: FOR UPDATE SKIP LOCKED. */
    List<Reservation> lockExpired(Instant now, int batchSize);

    void markConsumed(Long orderId);

    void markReleased(List<Long> reservationIds, Instant releasedAt);
}