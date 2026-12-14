package vn.edu.sales.infrastructure.persistence.idempotency;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import vn.edu.sales.application.port.out.IdempotencyStore;
import vn.edu.sales.infrastructure.persistence.DatabaseCircuitBreakerGuard;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

/** Cài đặt MySQL/H2 bằng JDBC. Được dựng trong IdempotencyConfig (không phải @Component). */
public class JdbcIdempotencyStore implements IdempotencyStore {
    private record Row(String requestHash, String status, int responseStatus, String responseBody) {
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate newTransaction;
    private final DatabaseCircuitBreakerGuard dbGuard;

    public JdbcIdempotencyStore(JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        this(jdbc, transactionManager, DatabaseCircuitBreakerGuard.noop());
    }

    public JdbcIdempotencyStore(JdbcTemplate jdbc, PlatformTransactionManager transactionManager,
                                DatabaseCircuitBreakerGuard dbGuard) {
        this.jdbc = jdbc;
        this.newTransaction = new TransactionTemplate(transactionManager);
        this.newTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.dbGuard = dbGuard == null ? DatabaseCircuitBreakerGuard.noop() : dbGuard;
    }

    @Override
    public boolean enabled() {
        return true;
    }

    @Override
    public Outcome begin(Long userId, String key, String requestHash, Instant leaseUntil) {
        return dbGuard.execute(() -> newTransaction.execute(status -> {
            jdbc.update("DELETE FROM idempotency_keys WHERE user_id = ? AND idempotency_key = ? AND expires_at < ?",
                    userId, key, Timestamp.from(Instant.now()));
            try {
                jdbc.update("INSERT INTO idempotency_keys (user_id, idempotency_key, request_hash, status, expires_at) "
                        + "VALUES (?, ?, ?, 'PROCESSING', ?)", userId, key, requestHash, Timestamp.from(leaseUntil));
                return Outcome.of(Kind.NEW);
            } catch (DuplicateKeyException duplicate) {
                List<Row> rows = jdbc.query("SELECT request_hash, status, response_status, response_body "
                                + "FROM idempotency_keys WHERE user_id = ? AND idempotency_key = ?",
                        (rs, i) -> new Row(rs.getString("request_hash"), rs.getString("status"),
                                rs.getInt("response_status"), rs.getString("response_body")), userId, key);
                if (rows.isEmpty()) return Outcome.of(Kind.IN_PROGRESS);
                Row row = rows.getFirst();
                if (!row.requestHash().equals(requestHash)) return Outcome.of(Kind.MISMATCH);
                if ("COMPLETED".equals(row.status())) {
                    return new Outcome(Kind.REPLAY, row.responseStatus(), row.responseBody());
                }
                return Outcome.of(Kind.IN_PROGRESS);
            }
        }));
    }

    @Override
    public void complete(Long userId, String key, int responseStatus, String responseBody, Instant expiresAt) {
        dbGuard.run(() -> jdbc.update("UPDATE idempotency_keys SET status = 'COMPLETED', response_status = ?, response_body = ?, "
                        + "expires_at = ? WHERE user_id = ? AND idempotency_key = ?",
                responseStatus, responseBody, Timestamp.from(expiresAt), userId, key));
    }

    @Override
    public void abandon(Long userId, String key) {
        dbGuard.run(() -> newTransaction.executeWithoutResult(status -> jdbc.update(
                "DELETE FROM idempotency_keys WHERE user_id = ? AND idempotency_key = ? AND status = 'PROCESSING'",
                userId, key)));
    }

    @Override
    public int deleteExpired(Instant now) {
        return dbGuard.execute(() -> jdbc.update("DELETE FROM idempotency_keys WHERE expires_at < ?",
                Timestamp.from(now)));
    }
}