package vn.edu.sales.application.port.out;

import java.time.Duration;

/**
 * Token-bucket storage behind the rate limiter.
 * An implementation must make "refill + consume" one atomic step per key, otherwise two
 * concurrent requests could both spend the last token.
 */
public interface RateLimitStore {

    record Policy(int capacity, int refillTokens, Duration refillPeriod) {
        public Policy {
            if (capacity < 1) throw new IllegalArgumentException("capacity must be >= 1");
            if (refillTokens < 1) throw new IllegalArgumentException("refillTokens must be >= 1");
            if (refillPeriod == null || refillPeriod.toMillis() < 1)
                throw new IllegalArgumentException("refillPeriod must be at least 1 ms");
        }

        public long refillPeriodMillis() {
            return refillPeriod.toMillis();
        }
    }

    /**
     * @param remaining        whole tokens left after this call
     * @param retryAfterMillis time until one token is available again; 0 when the call was allowed
     */
    record Decision(boolean allowed, long remaining, long retryAfterMillis) {
        public static final Decision ALLOWED = new Decision(true, Long.MAX_VALUE, 0);

        public static Decision denied(long retryAfterMillis) {
            return new Decision(false, 0, Math.max(1, retryAfterMillis));
        }

        public long retryAfterSeconds() {
            return allowed ? 0 : Math.max(1, (retryAfterMillis + 999) / 1000);
        }
    }

    Decision tryConsume(String key, Policy policy);
}