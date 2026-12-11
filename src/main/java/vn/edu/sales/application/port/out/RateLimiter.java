package vn.edu.sales.application.port.out;

/**
 * Rate limiting rules used by the HTTP layer: one general bucket per client address
 * and one strict bucket per (client address, account) for the login endpoint.
 */
public interface RateLimiter {

    RateLimitStore.Decision checkApi(String clientIp);

    RateLimitStore.Decision checkLogin(String clientIp, String account);

    RateLimiter ALLOW_ALL = new RateLimiter() {
        @Override
        public RateLimitStore.Decision checkApi(String clientIp) {
            return RateLimitStore.Decision.ALLOWED;
        }

        @Override
        public RateLimitStore.Decision checkLogin(String clientIp, String account) {
            return RateLimitStore.Decision.ALLOWED;
        }
    };
}