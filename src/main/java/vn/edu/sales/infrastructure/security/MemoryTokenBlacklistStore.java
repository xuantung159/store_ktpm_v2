package vn.edu.sales.infrastructure.security;

import vn.edu.sales.application.port.out.TokenBlacklistStore;

import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory token blacklist storing revoked {@code jti} values until their natural expiration time.
 * Bounded by {@code maxTrackedTokens} so long-running instances cannot leak memory.
 */
public class MemoryTokenBlacklistStore implements TokenBlacklistStore {
    private final Clock clock;
    private final int maxTrackedTokens;
    private final ConcurrentHashMap<String, Instant> revoked = new ConcurrentHashMap<>();

    public MemoryTokenBlacklistStore(Clock clock, int maxTrackedTokens) {
        if (maxTrackedTokens < 1) {
            throw new IllegalArgumentException("maxTrackedTokens must be >= 1");
        }
        this.clock = Objects.requireNonNull(clock);
        this.maxTrackedTokens = maxTrackedTokens;
    }

    @Override
    public void blacklist(String tokenId, Instant expiresAt) {
        if (tokenId == null || tokenId.isBlank() || expiresAt == null) {
            return;
        }
        Instant now = clock.instant();
        if (!expiresAt.isAfter(now)) {
            return;
        }
        if (revoked.size() >= maxTrackedTokens && !revoked.containsKey(tokenId)) {
            evictExpired(now);
            if (revoked.size() >= maxTrackedTokens) {
                evictSoonestExpiring();
            }
        }
        revoked.put(tokenId, expiresAt);
    }

    @Override
    public boolean isBlacklisted(String tokenId) {
        if (tokenId == null || tokenId.isBlank()) {
            return false;
        }
        Instant expiresAt = revoked.get(tokenId);
        if (expiresAt == null) {
            return false;
        }
        if (!expiresAt.isAfter(clock.instant())) {
            revoked.remove(tokenId, expiresAt);
            return false;
        }
        return true;
    }

    public int trackedTokens() {
        return revoked.size();
    }

    private void evictExpired(Instant now) {
        revoked.entrySet().removeIf(entry -> !entry.getValue().isAfter(now));
    }

    private void evictSoonestExpiring() {
        revoked.entrySet().stream()
                .min(Comparator.comparing(Map.Entry::getValue))
                .ifPresent(oldest -> revoked.remove(oldest.getKey(), oldest.getValue()));
    }
}
