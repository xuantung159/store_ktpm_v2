package vn.edu.sales.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Bật/tắt Spring Scheduling theo cấu hình {@code app.scheduling.enabled} (mặc định {@code true}).
 * Khi chạy nhiều instance (Horizontal Scaling), chỉ bật {@code APP_SCHEDULING_ENABLED=true} ở 1 instance
 * leader (ví dụ {@code api-1}) và đặt {@code false} ở các instance còn lại để tránh chạy trùng tác vụ nền.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(prefix = "app.scheduling", name = "enabled", havingValue = "true", matchIfMissing = true)
public class SchedulingConfig {
}
