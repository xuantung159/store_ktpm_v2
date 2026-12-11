package vn.edu.sales.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

@ConfigurationProperties(prefix = "app.resilience.circuit-breaker")
public class CircuitBreakerProperties {
    private BreakerSettings productCache = BreakerSettings.defaultProductCache();
    private BreakerSettings database = BreakerSettings.defaultDatabase();

    public BreakerSettings getProductCache() {
        return productCache;
    }

    public void setProductCache(BreakerSettings productCache) {
        this.productCache = productCache == null ? BreakerSettings.defaultProductCache() : productCache;
    }

    public BreakerSettings getDatabase() {
        return database;
    }

    public void setDatabase(BreakerSettings database) {
        this.database = database == null ? BreakerSettings.defaultDatabase() : database;
    }

    public static class BreakerSettings {
        private boolean enabled = true;
        private int slidingWindowSize = 10;
        private int minimumNumberOfCalls = 5;
        private float failureRateThreshold = 50.0f;
        private float slowCallRateThreshold = 50.0f;
        private Duration slowCallDurationThreshold = Duration.ofMillis(200);
        private Duration waitDurationInOpenState = Duration.ofSeconds(15);
        private int permittedNumberOfCallsInHalfOpenState = 3;

        static BreakerSettings defaultProductCache() {
            return new BreakerSettings();
        }

        static BreakerSettings defaultDatabase() {
            BreakerSettings settings = new BreakerSettings();
            settings.setSlowCallRateThreshold(80.0f);
            settings.setSlowCallDurationThreshold(Duration.ofSeconds(2));
            return settings;
        }

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public int getSlidingWindowSize() {
            return slidingWindowSize;
        }

        public void setSlidingWindowSize(int slidingWindowSize) {
            this.slidingWindowSize = slidingWindowSize;
        }

        public int getMinimumNumberOfCalls() {
            return minimumNumberOfCalls;
        }

        public void setMinimumNumberOfCalls(int minimumNumberOfCalls) {
            this.minimumNumberOfCalls = minimumNumberOfCalls;
        }

        public float getFailureRateThreshold() {
            return failureRateThreshold;
        }

        public void setFailureRateThreshold(float failureRateThreshold) {
            this.failureRateThreshold = failureRateThreshold;
        }

        public float getSlowCallRateThreshold() {
            return slowCallRateThreshold;
        }

        public void setSlowCallRateThreshold(float slowCallRateThreshold) {
            this.slowCallRateThreshold = slowCallRateThreshold;
        }

        public Duration getSlowCallDurationThreshold() {
            return slowCallDurationThreshold;
        }

        public void setSlowCallDurationThreshold(Duration slowCallDurationThreshold) {
            this.slowCallDurationThreshold = slowCallDurationThreshold;
        }

        public Duration getWaitDurationInOpenState() {
            return waitDurationInOpenState;
        }

        public void setWaitDurationInOpenState(Duration waitDurationInOpenState) {
            this.waitDurationInOpenState = waitDurationInOpenState;
        }

        public int getPermittedNumberOfCallsInHalfOpenState() {
            return permittedNumberOfCallsInHalfOpenState;
        }

        public void setPermittedNumberOfCallsInHalfOpenState(int permittedNumberOfCallsInHalfOpenState) {
            this.permittedNumberOfCallsInHalfOpenState = permittedNumberOfCallsInHalfOpenState;
        }
    }
}
