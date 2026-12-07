package vn.edu.sales.infrastructure.persistence.product;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Cache dedicated to the TOTAL number of results (Task 3.3): COUNT(*) for a keyword is shared
 * across all pages, so it only needs to be recalculated after each {@code ttl}. Product lists for
 * each page are still read from the database.
 *
 * <p>This is a local cache within each process. It only contains values derived from the database
 * and does not affect correctness; when running multiple instances, each instance has its own
 * counter.
 */
public class SearchCountCache {
    private final Duration ttl;
    private final Clock clock;
    private final int maxEntries;
    private final Map<String, Entry> entries = new ConcurrentHashMap<>();

    public SearchCountCache(Duration ttl, Clock clock, int maxEntries) {
        if (ttl == null || ttl.isNegative()) throw new IllegalArgumentException("ttl không được âm");
        if (maxEntries < 1) throw new IllegalArgumentException("maxEntries phải >= 1");
        this.ttl = ttl;
        this.clock = clock;
        this.maxEntries = maxEntries;
    }

    public long get(String key, LongSupplier loader) {
        if (ttl.isZero()) return loader.getAsLong();
        Instant now = clock.instant();
        Entry cached = entries.get(key);
        if (cached != null && now.isBefore(cached.expiresAt())) return cached.value();
        long value = loader.getAsLong();
        if (entries.size() >= maxEntries) entries.clear();
        entries.put(key, new Entry(value, now.plus(ttl)));
        return value;
    }

    private record Entry(long value, Instant expiresAt) {
    }
}