package vn.edu.sales.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Cấu hình giám sát Prometheus/Micrometer tại nhóm thuộc tính app.monitoring.*.
 */
@ConfigurationProperties(prefix = "app.monitoring")
public class MonitoringProperties {
    private String environment = "local";
    private final PrometheusSettings prometheus = new PrometheusSettings();

    public String getEnvironment() {
        return environment;
    }

    public void setEnvironment(String environment) {
        this.environment = environment == null || environment.isBlank() ? "local" : environment.trim();
    }

    public PrometheusSettings getPrometheus() {
        return prometheus;
    }

    public static class PrometheusSettings {
        /**
         * Cho phép Prometheus scrape trực tiếp /actuator/prometheus khi không cấu hình scrape-token.
         * Nếu scrape-token khác rỗng, endpoint bắt buộc có Bearer scrape-token hoặc JWT ADMIN.
         */
        private boolean publicEnabled = true;
        private String scrapeToken = "";

        public boolean isPublicEnabled() {
            return publicEnabled;
        }

        public void setPublicEnabled(boolean publicEnabled) {
            this.publicEnabled = publicEnabled;
        }

        public String getScrapeToken() {
            return scrapeToken;
        }

        public void setScrapeToken(String scrapeToken) {
            this.scrapeToken = scrapeToken == null ? "" : scrapeToken.trim();
        }
    }
}
