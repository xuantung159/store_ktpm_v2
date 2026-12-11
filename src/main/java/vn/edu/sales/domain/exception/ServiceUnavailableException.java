package vn.edu.sales.domain.exception;

/**
 * Ném ra khi Circuit Breaker đang mở (OPEN) để fail-fast thay vì tiếp tục dồn tải vào hạ tầng gặp sự cố.
 */
public class ServiceUnavailableException extends RuntimeException {
    private final long retryAfterSeconds;

    public ServiceUnavailableException(String message, long retryAfterSeconds) {
        super(message);
        this.retryAfterSeconds = Math.max(1L, retryAfterSeconds);
    }

    public long retryAfterSeconds() {
        return retryAfterSeconds;
    }
}
