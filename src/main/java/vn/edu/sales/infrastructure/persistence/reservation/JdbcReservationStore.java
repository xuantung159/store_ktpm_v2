package vn.edu.sales.infrastructure.persistence.reservation;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;
import vn.edu.sales.application.port.out.ReservationStore;
import vn.edu.sales.infrastructure.persistence.DatabaseCircuitBreakerGuard;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.stream.Collectors;

@Component
public class JdbcReservationStore implements ReservationStore {
    private static final String COLUMNS = "id, order_id, product_id, quantity, status, expires_at";
    private static final RowMapper<Reservation> MAPPER = (rs, row) -> new Reservation(
            rs.getLong("id"), rs.getLong("order_id"), rs.getLong("product_id"), rs.getInt("quantity"),
            rs.getString("status"), rs.getTimestamp("expires_at").toInstant());

    private final JdbcTemplate jdbc;
    private final DatabaseCircuitBreakerGuard dbGuard;

    public JdbcReservationStore(JdbcTemplate jdbc) {
        this(jdbc, DatabaseCircuitBreakerGuard.noop());
    }

    @Autowired
    public JdbcReservationStore(JdbcTemplate jdbc, DatabaseCircuitBreakerGuard dbGuard) {
        this.jdbc = jdbc;
        this.dbGuard = dbGuard == null ? DatabaseCircuitBreakerGuard.noop() : dbGuard;
    }

    @Override
    public void hold(Long orderId, List<Line> lines, Instant expiresAt) {
        dbGuard.run(() -> {
            for (Line line : lines) {
                jdbc.update("INSERT INTO inventory_reservations (order_id, product_id, quantity, status, expires_at, created_at) "
                                + "VALUES (?, ?, ?, 'ACTIVE', ?, ?)",
                        orderId, line.productId(), line.quantity(), Timestamp.from(expiresAt), Timestamp.from(Instant.now()));
            }
        });
    }

    @Override
    public List<Reservation> lockByOrderId(Long orderId) {
        return dbGuard.execute(() -> jdbc.query("SELECT " + COLUMNS + " FROM inventory_reservations WHERE order_id = ? "
                + "ORDER BY id FOR UPDATE", MAPPER, orderId));
    }

    @Override
    public List<Reservation> lockExpired(Instant now, int batchSize) {
        return dbGuard.execute(() -> jdbc.query("SELECT " + COLUMNS + " FROM inventory_reservations "
                + "WHERE status = 'ACTIVE' AND expires_at < ? ORDER BY expires_at, id LIMIT ? "
                + "FOR UPDATE SKIP LOCKED", MAPPER, Timestamp.from(now), batchSize));
    }

    @Override
    public void markConsumed(Long orderId) {
        dbGuard.run(() -> jdbc.update("UPDATE inventory_reservations SET status = 'CONSUMED' WHERE order_id = ? AND status = 'ACTIVE'",
                orderId));
    }

    @Override
    public void markReleased(List<Long> reservationIds, Instant releasedAt) {
        if (reservationIds.isEmpty()) return;
        String marks = reservationIds.stream().map(id -> "?").collect(Collectors.joining(","));
        Object[] args = new Object[reservationIds.size() + 1];
        args[0] = Timestamp.from(releasedAt);
        for (int i = 0; i < reservationIds.size(); i++) args[i + 1] = reservationIds.get(i);
        dbGuard.run(() -> jdbc.update("UPDATE inventory_reservations SET status = 'RELEASED', released_at = ? WHERE id IN (" + marks + ")",
                args));
    }
}