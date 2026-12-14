package vn.edu.sales.infrastructure.security;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MemoryTokenBlacklistStoreTest {
    private static final Instant START = Instant.parse("2026-06-01T00:00:00Z");

    @Test
    void tracksRevokedTokenUntilExpirationThenEvictsLazily() {
        MutableClock clock = new MutableClock(START);
        MemoryTokenBlacklistStore store = new MemoryTokenBlacklistStore(clock, 100);

        store.blacklist("jti-1", START.plusSeconds(60));
        assertThat(store.isBlacklisted("jti-1")).isTrue();
        assertThat(store.isBlacklisted("jti-other")).isFalse();

        clock.advance(Duration.ofSeconds(60));
        assertThat(store.isBlacklisted("jti-1")).isFalse();
        assertThat(store.trackedTokens()).isZero();
    }

    @Test
    void ignoresBlankOrAlreadyExpiredTokens() {
        MutableClock clock = new MutableClock(START);
        MemoryTokenBlacklistStore store = new MemoryTokenBlacklistStore(clock, 10);

        store.blacklist(null, START.plusSeconds(60));
        store.blacklist("   ", START.plusSeconds(60));
        store.blacklist("jti-past", START.minusSeconds(1));
        store.blacklist("jti-now", START);
        store.blacklist("jti-null-exp", null);

        assertThat(store.trackedTokens()).isZero();
        assertThat(store.isBlacklisted("jti-past")).isFalse();
        assertThat(store.isBlacklisted("")).isFalse();
        assertThat(store.isBlacklisted(null)).isFalse();
    }

    @Test
    void evictsExpiredOrSoonestExpiringEntriesWhenCapacityReached() {
        MutableClock clock = new MutableClock(START);
        MemoryTokenBlacklistStore store = new MemoryTokenBlacklistStore(clock, 2);

        store.blacklist("jti-soon", START.plusSeconds(30));
        store.blacklist("jti-later", START.plusSeconds(120));
        store.blacklist("jti-newest", START.plusSeconds(180));

        assertThat(store.trackedTokens()).isEqualTo(2);
        assertThat(store.isBlacklisted("jti-soon")).isFalse();
        assertThat(store.isBlacklisted("jti-later")).isTrue();
        assertThat(store.isBlacklisted("jti-newest")).isTrue();
    }

    @Test
    void rejectsNonPositiveMaxEntries() {
        assertThatThrownBy(() -> new MemoryTokenBlacklistStore(Clock.systemUTC(), 0))
                .isInstanceOf(IllegalArgumentException.class);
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
