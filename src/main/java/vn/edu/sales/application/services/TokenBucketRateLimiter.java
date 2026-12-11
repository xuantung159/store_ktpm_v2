package vn.edu.sales.application.services;

import vn.edu.sales.application.port.out.RateLimitStore;
import vn.edu.sales.application.port.out.RateLimiter;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;

/**
 * Token-bucket rules on top of a {@link RateLimitStore}. The same rules run against the
 * in-memory store or the Redis store, so an experiment can change only where the state lives.
 */
public class TokenBucketRateLimiter implements RateLimiter {
    private static final String UNKNOWN = "unknown";

    private final RateLimitStore store;
    private final RateLimitStore.Policy apiPolicy;
    private final RateLimitStore.Policy loginPolicy;

    public TokenBucketRateLimiter(RateLimitStore store, RateLimitStore.Policy apiPolicy,
                                  RateLimitStore.Policy loginPolicy) {
        this.store = store;
        this.apiPolicy = apiPolicy;
        this.loginPolicy = loginPolicy;
    }

    @Override
    public RateLimitStore.Decision checkApi(String clientIp) {
        return store.tryConsume("api:" + normalize(clientIp), apiPolicy);
    }

    @Override
    public RateLimitStore.Decision checkLogin(String clientIp, String account) {
        String subject = normalize(clientIp) + "|" + normalize(account);
        return store.tryConsume("login:" + sha256(subject), loginPolicy);
    }

    private static String normalize(String value) {
        if (value == null || value.isBlank()) return UNKNOWN;
        return value.trim().toLowerCase(Locale.ROOT);
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}