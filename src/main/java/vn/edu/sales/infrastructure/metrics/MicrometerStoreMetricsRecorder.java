package vn.edu.sales.infrastructure.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import vn.edu.sales.application.port.out.StoreMetricsRecorder;
import vn.edu.sales.domain.model.OrderStatus;

import java.math.BigDecimal;
import java.util.Objects;

/**
 * Adapter Micrometer ghi nhận các chỉ số nghiệp vụ của Single Store Service để Prometheus scrape.
 */
public class MicrometerStoreMetricsRecorder implements StoreMetricsRecorder {
    public static final String ORDERS_PLACED = "store.orders.placed";
    public static final String ORDERS_REVENUE = "store.orders.revenue";
    public static final String ORDERS_STATUS_TRANSITIONS = "store.orders.status.transitions";
    public static final String AUTH_LOGIN_ATTEMPTS = "store.auth.login.attempts";
    public static final String AUTH_REGISTRATIONS = "store.auth.registrations";

    private final MeterRegistry registry;
    private final Counter ordersCreatedCounter;
    private final Counter ordersRevenueCounter;
    private final Counter authRegistrationsCounter;

    public MicrometerStoreMetricsRecorder(MeterRegistry registry) {
        this.registry = Objects.requireNonNull(registry);
        this.ordersCreatedCounter = Counter.builder(ORDERS_PLACED)
                .description("Tổng số đơn hàng được tạo thành công")
                .register(registry);
        this.ordersRevenueCounter = Counter.builder(ORDERS_REVENUE)
                .description("Tổng doanh thu đơn hàng đã tạo (VND)")
                .baseUnit("vnd")
                .register(registry);
        this.authRegistrationsCounter = Counter.builder(AUTH_REGISTRATIONS)
                .description("Tổng số tài khoản khách hàng đăng ký thành công")
                .register(registry);

        // Khởi tạo trước các series phổ biến để biểu đồ Grafana hiển thị 0 thay vì No Data.
        for (String outcome : new String[]{"success", "invalid_credentials", "throttled"}) {
            loginCounter(outcome);
        }
    }

    @Override
    public void recordOrderCreated(BigDecimal totalAmount) {
        ordersCreatedCounter.increment();
        if (totalAmount != null && totalAmount.signum() > 0) {
            ordersRevenueCounter.increment(totalAmount.doubleValue());
        }
    }

    @Override
    public void recordOrderStatusChanged(OrderStatus from, OrderStatus to) {
        if (from == null || to == null || from == to) {
            return;
        }
        Counter.builder(ORDERS_STATUS_TRANSITIONS)
                .description("Số lần chuyển trạng thái đơn hàng")
                .tag("from", from.name())
                .tag("to", to.name())
                .register(registry)
                .increment();
    }

    @Override
    public void recordAuthLogin(String outcome) {
        String normalized = (outcome == null || outcome.isBlank()) ? "unknown" : outcome.trim();
        loginCounter(normalized).increment();
    }

    @Override
    public void recordAuthRegistration() {
        authRegistrationsCounter.increment();
    }

    private Counter loginCounter(String outcome) {
        return Counter.builder(AUTH_LOGIN_ATTEMPTS)
                .description("Số lượt đăng nhập phân loại theo kết quả")
                .tag("outcome", outcome)
                .register(registry);
    }
}
