package vn.edu.sales.application.port.out;

import vn.edu.sales.domain.model.OrderStatus;

import java.math.BigDecimal;

/**
 * Outbound port ghi nhận các chỉ số nghiệp vụ (order, auth) mà không làm tầng application
 * phụ thuộc trực tiếp vào Micrometer/Prometheus.
 */
public interface StoreMetricsRecorder {
    StoreMetricsRecorder NOOP = new StoreMetricsRecorder() {
        @Override
        public void recordOrderCreated(BigDecimal totalAmount) {
        }

        @Override
        public void recordOrderStatusChanged(OrderStatus from, OrderStatus to) {
        }

        @Override
        public void recordAuthLogin(String outcome) {
        }

        @Override
        public void recordAuthRegistration() {
        }
    };

    void recordOrderCreated(BigDecimal totalAmount);

    void recordOrderStatusChanged(OrderStatus from, OrderStatus to);

    void recordAuthLogin(String outcome);

    void recordAuthRegistration();
}
