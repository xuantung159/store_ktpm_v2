package vn.edu.sales.application.port.out;

import java.time.Instant;

/**
 * Lưu khóa idempotency (bảng idempotency_keys). Khi cờ IDEMPOTENCY_ENABLED tắt dùng {@link #NOOP}
 * (Null Object): bộ lọc bỏ qua hoàn toàn, không đụng tới database.
 */
public interface IdempotencyStore {
    enum Kind { NEW, REPLAY, MISMATCH, IN_PROGRESS }

    /** responseStatus/responseBody chỉ có nghĩa khi kind == REPLAY. */
    record Outcome(Kind kind, int responseStatus, String responseBody) {
        public static Outcome of(Kind kind) {
            return new Outcome(kind, 0, null);
        }
    }

    boolean enabled();

    /**
     * Đăng ký khóa trong transaction riêng và commit ngay để request song song thấy PROCESSING.
     * leaseUntil: hạn của bản ghi PROCESSING (nếu máy chủ chết giữa chừng, khóa tự hết hiệu lực).
     */
    Outcome begin(Long userId, String key, String requestHash, Instant leaseUntil);

    /** Đánh dấu COMPLETED và lưu response; chạy trong transaction của caller (cùng transaction với đơn hàng). */
    void complete(Long userId, String key, int responseStatus, String responseBody, Instant expiresAt);

    /** Xóa bản ghi PROCESSING khi xử lý thất bại để client được thử lại cùng khóa. */
    void abandon(Long userId, String key);

    /** Dọn các khóa đã hết hạn; trả về số bản ghi đã xóa. */
    int deleteExpired(Instant now);

    IdempotencyStore NOOP = new IdempotencyStore() {
        @Override public boolean enabled() { return false; }
        @Override public Outcome begin(Long userId, String key, String requestHash, Instant leaseUntil) {
            return Outcome.of(Kind.NEW);
        }
        @Override public void complete(Long userId, String key, int responseStatus, String responseBody, Instant expiresAt) { }
        @Override public void abandon(Long userId, String key) { }
        @Override public int deleteExpired(Instant now) { return 0; }
    };
}