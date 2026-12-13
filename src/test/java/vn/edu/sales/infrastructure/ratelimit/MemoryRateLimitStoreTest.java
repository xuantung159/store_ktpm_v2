package vn.edu.sales.infrastructure.ratelimit;

import org.junit.jupiter.api.Test;
import vn.edu.sales.application.port.out.RateLimitStore;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class MemoryRateLimitStoreTest {
    private static final RateLimitStore.Policy THREE_PER_TEN_SECONDS =
            new RateLimitStore.Policy(3, 1, Duration.ofSeconds(10));

    private final MutableClock clock = new MutableClock();
    private final MemoryRateLimitStore store = new MemoryRateLimitStore(clock, 1_000);

    @Test
    void allowsABurstUpToCapacityThenDeniesWithTheWaitForOneToken() {
        assertThat(store.tryConsume("k", THREE_PER_TEN_SECONDS).remaining()).isEqualTo(2);
        assertThat(store.tryConsume("k", THREE_PER_TEN_SECONDS).remaining()).isEqualTo(1);
        assertThat(store.tryConsume("k", THREE_PER_TEN_SECONDS).remaining()).isZero();

        RateLimitStore.Decision denied = store.tryConsume("k", THREE_PER_TEN_SECONDS);

        assertThat(denied.allowed()).isFalse();
        assertThat(denied.retryAfterMillis()).isEqualTo(10_000);
        assertThat(denied.retryAfterSeconds()).isEqualTo(10);
    }

    @Test
    void refillsContinuouslyAndDoesNotExceedCapacity() {
        for (int i = 0; i < 3; i++) store.tryConsume("k", THREE_PER_TEN_SECONDS);

        clock.advance(Duration.ofSeconds(4));
        assertThat(store.tryConsume("k", THREE_PER_TEN_SECONDS).retryAfterMillis()).isEqualTo(6_000);

        clock.advance(Duration.ofSeconds(6));
        assertThat(store.tryConsume("k", THREE_PER_TEN_SECONDS).allowed()).isTrue();

        clock.advance(Duration.ofDays(1));
        int allowed = 0;
        for (int i = 0; i < 10; i++) if (store.tryConsume("k", THREE_PER_TEN_SECONDS).allowed()) allowed++;
        assertThat(allowed).isEqualTo(3);
    }

    @Test
    void keysDoNotShareTokens() {
        for (int i = 0; i < 3; i++) store.tryConsume("a", THREE_PER_TEN_SECONDS);

        assertThat(store.tryConsume("a", THREE_PER_TEN_SECONDS).allowed()).isFalse();
        assertThat(store.tryConsume("b", THREE_PER_TEN_SECONDS).allowed()).isTrue();
    }

    @Test
    void idleBucketsAreEvictedWhenTheTrackingLimitIsReached() {
        MemoryRateLimitStore small = new MemoryRateLimitStore(clock, 2);
        small.tryConsume("a", THREE_PER_TEN_SECONDS);
        small.tryConsume("b", THREE_PER_TEN_SECONDS);

        clock.advance(Duration.ofSeconds(40));

        assertThat(small.tryConsume("c", THREE_PER_TEN_SECONDS).allowed()).isTrue();
        assertThat(small.trackedKeys()).isEqualTo(1);
    }

    @Test
    void newKeysAreRefusedWhileEveryTrackedBucketIsStillInUse() {
        MemoryRateLimitStore small = new MemoryRateLimitStore(clock, 2);
        small.tryConsume("a", THREE_PER_TEN_SECONDS);
        small.tryConsume("b", THREE_PER_TEN_SECONDS);

        RateLimitStore.Decision decision = small.tryConsume("c", THREE_PER_TEN_SECONDS);

        assertThat(decision.allowed()).isFalse();
        assertThat(small.tryConsume("a", THREE_PER_TEN_SECONDS).allowed()).isTrue();
    }

    @Test
    void concurrentCallersNeverSpendMoreTokensThanTheBucketHolds() throws Exception {
        RateLimitStore.Policy fifty = new RateLimitStore.Policy(50, 1, Duration.ofHours(1));
        AtomicInteger allowed = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(8);
        try {
            List<Future<?>> workers = new ArrayList<>();
            for (int worker = 0; worker < 8; worker++) {
                workers.add(executor.submit(() -> {
                    start.await();
                    for (int i = 0; i < 100; i++) if (store.tryConsume("hot", fifty).allowed()) allowed.incrementAndGet();
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> worker : workers) worker.get(20, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
        assertThat(allowed.get()).isEqualTo(50);
    }

    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-12-01T00:00:00Z");

        void advance(Duration duration) { now = now.plus(duration); }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }

        @Override public Clock withZone(ZoneId zone) { return this; }

        @Override public Instant instant() { return now; }
    }
}