package vn.edu.sales.infrastructure.persistence.product;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SearchCountCacheTest {
    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-01T00:00:00Z"));
    private final AtomicInteger loads = new AtomicInteger();

    @Test
    void zeroTtlDisablesTheCacheLikePhase1() {
        SearchCountCache cache = new SearchCountCache(Duration.ZERO, clock, 10);

        assertThat(cache.get("laptop", () -> 5)).isEqualTo(5);
        assertThat(cache.get("laptop", () -> 6)).isEqualTo(6);
    }

    @Test
    void valueIsReusedUntilTheTtlExpires() {
        SearchCountCache cache = new SearchCountCache(Duration.ofSeconds(30), clock, 10);

        assertThat(cache.get("laptop", counting(12))).isEqualTo(12);
        assertThat(cache.get("laptop", counting(99))).isEqualTo(12);
        assertThat(loads.get()).isEqualTo(1);

        clock.advance(Duration.ofSeconds(29));
        assertThat(cache.get("laptop", counting(99))).isEqualTo(12);

        clock.advance(Duration.ofSeconds(1));
        assertThat(cache.get("laptop", counting(13))).isEqualTo(13);
        assertThat(loads.get()).isEqualTo(2);
    }

    @Test
    void differentKeysAreCountedSeparately() {
        SearchCountCache cache = new SearchCountCache(Duration.ofMinutes(1), clock, 10);

        assertThat(cache.get("laptop", () -> 3)).isEqualTo(3);
        assertThat(cache.get("chuột", () -> 8)).isEqualTo(8);
        assertThat(cache.get("laptop", () -> 0)).isEqualTo(3);
    }

    @Test
    void memoryIsBoundedByDroppingEverythingWhenFull() {
        SearchCountCache cache = new SearchCountCache(Duration.ofMinutes(1), clock, 2);
        cache.get("a", counting(1));
        cache.get("b", counting(2));
        assertThat(loads.get()).isEqualTo(2);

        cache.get("c", counting(3));
        cache.get("a", counting(1));
        assertThat(loads.get()).isEqualTo(4);
    }

    @Test
    void rejectsInvalidConfiguration() {
        assertThatThrownBy(() -> new SearchCountCache(Duration.ofSeconds(-1), clock, 10))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SearchCountCache(null, clock, 10))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SearchCountCache(Duration.ofSeconds(1), clock, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private java.util.function.LongSupplier counting(long value) {
        return () -> {
            loads.incrementAndGet();
            return value;
        };
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant now) { this.now = now; }

        void advance(Duration duration) { now = now.plus(duration); }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }

        @Override public Clock withZone(ZoneId zone) { return this; }

        @Override public Instant instant() { return now; }
    }
}