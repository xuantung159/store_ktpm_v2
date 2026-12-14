package vn.edu.sales.application.port.out;

import java.time.Instant;

/**
 * Tracks individually revoked JWT identifiers ({@code jti}) until their natural expiration time.
 */
public interface TokenBlacklistStore {
    TokenBlacklistStore NOOP = new TokenBlacklistStore() {
        @Override
        public void blacklist(String tokenId, Instant expiresAt) {
        }

        @Override
        public boolean isBlacklisted(String tokenId) {
            return false;
        }
    };

    void blacklist(String tokenId, Instant expiresAt);

    boolean isBlacklisted(String tokenId);
}
