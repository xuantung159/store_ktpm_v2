package vn.edu.sales.infrastructure.scheduling;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import vn.edu.sales.application.services.ReservationService;

/** Chạy định kỳ khi RESERVATION_ENABLED=true; nhiều instance cùng chạy được nhờ SKIP LOCKED. */
@Component
@EnableScheduling
@ConditionalOnProperty(prefix = "app.reservation", name = "enabled", havingValue = "true")
public class ReservationExpiryJob {
    private static final Logger log = LoggerFactory.getLogger(ReservationExpiryJob.class);
    private static final int MAX_BATCHES_PER_RUN = 20;

    private final ReservationService reservations;

    public ReservationExpiryJob(ReservationService reservations) {
        this.reservations = reservations;
    }

    @Scheduled(fixedDelayString = "${app.reservation.job-interval-ms:5000}")
    public void releaseExpired() {
        int total = 0;
        for (int batch = 0; batch < MAX_BATCHES_PER_RUN; batch++) {
            int released = reservations.expireDue();
            total += released;
            if (released < reservations.batchSize()) break;
        }
        if (total > 0) log.info("Đã giải phóng {} bản ghi giữ chỗ hết hạn", total);
    }
}