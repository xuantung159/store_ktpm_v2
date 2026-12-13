package vn.edu.sales.infrastructure.ratelimit;

import vn.edu.sales.application.port.out.RateLimitStore;

import java.time.Clock;
import java.util.concurrent.ConcurrentHashMap;

public class MemoryRateLimitStore implements RateLimitStore {
    private final Clock clock;
    private final int maxTrackedKeys;
    private final ConcurrentHashMap<String, State> buckets = new ConcurrentHashMap<>();

    public MemoryRateLimitStore(Clock clock, int maxTrackedKeys) {
        if (maxTrackedKeys < 1) throw new IllegalArgumentException("maxTrackedKeys must be >= 1");
        this.clock = clock;
        this.maxTrackedKeys = maxTrackedKeys;
    }

    @Override
    public Decision tryConsume(String key, Policy policy) {
        long now = clock.millis();
        if (buckets.size() >= maxTrackedKeys && !buckets.containsKey(key)) {
            evictIdleBuckets(now);
            if (buckets.size() >= maxTrackedKeys) return Decision.denied(1000);
        }
        Decision[] result = new Decision[1];
        buckets.compute(key, (ignored, current) -> {
            long base = current == null ? now : Math.max(now, current.updatedAtMillis());
            double tokens = current == null ? policy.capacity() : refill(current, base, policy);
            if (tokens >= 1.0) {
                tokens -= 1.0;
                result[0] = new Decision(true, (long) Math.floor(tokens), 0);
            } else {
                result[0] = Decision.denied(millisUntil(1.0 - tokens, policy));
            }
            return new State(tokens, base, base + millisUntil(policy.capacity() - tokens, policy));
        });
        return result[0];
    }

    /** Number of buckets currently tracked; exposed for tests and diagnostics. */
    public int trackedKeys() {
        return buckets.size();
    }

    private void evictIdleBuckets(long now) {
        buckets.entrySet().removeIf(entry -> now >= entry.getValue().fullAtMillis());
    }

    private static double refill(State state, long now, Policy policy) {
        long elapsed = Math.max(0, now - state.updatedAtMillis());
        double added = (double) elapsed * policy.refillTokens() / policy.refillPeriodMillis();
        return Math.min(policy.capacity(), state.tokens() + added);
    }

    private static long millisUntil(double missingTokens, Policy policy) {
        return (long) Math.ceil(missingTokens * policy.refillPeriodMillis() / policy.refillTokens());
    }

    private record State(double tokens, long updatedAtMillis, long fullAtMillis) {
    }
}