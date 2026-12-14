package vn.edu.sales.infrastructure.scheduling;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import vn.edu.sales.application.port.out.IdempotencyStore;

import java.time.Instant;

/**
 * Dọn các khóa idempotency đã hết hạn khi {@code IDEMPOTENCY_ENABLED=true} và {@code APP_SCHEDULING_ENABLED=true}.
 * Khi chạy nhiều instance, chỉ bật scheduler ở 1 instance leader.
 */
@Component
@ConditionalOnProperty(prefix = "app.idempotency", name = "enabled", havingValue = "true")
public class IdempotencyCleanupJob {
    private static final Logger log = LoggerFactory.getLogger(IdempotencyCleanupJob.class);

    private final IdempotencyStore store;

    public IdempotencyCleanupJob(IdempotencyStore store) {
        this.store = store;
    }

    @Scheduled(fixedDelayString = "${app.idempotency.cleanup-interval-ms:3600000}")
    public void deleteExpiredKeys() {
        int deleted = store.deleteExpired(Instant.now());
        if (deleted > 0) log.info("Đã xóa {} khóa idempotency hết hạn", deleted);
    }
}