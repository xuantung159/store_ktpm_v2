package vn.edu.sales.application.services;

import org.junit.jupiter.api.Test;
import vn.edu.sales.application.port.out.RateLimitStore;
import vn.edu.sales.application.port.out.RateLimiter;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TokenBucketRateLimiterTest {
    private final RateLimitStore.Policy api = new RateLimitStore.Policy(100, 50, Duration.ofSeconds(1));
    private final RateLimitStore.Policy login = new RateLimitStore.Policy(5, 5, Duration.ofMinutes(15));
    private final List<String> keys = new ArrayList<>();
    private final List<RateLimitStore.Policy> policies = new ArrayList<>();
    private final RateLimitStore recording = (key, policy) -> {
        keys.add(key);
        policies.add(policy);
        return RateLimitStore.Decision.ALLOWED;
    };
    private final TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(recording, api, login);

    @Test
    void apiChecksUseTheClientAddressAndTheApiPolicy() {
        limiter.checkApi(" 203.0.113.7 ");

        assertThat(keys).containsExactly("api:203.0.113.7");
        assertThat(policies).containsExactly(api);
    }

    @Test
    void loginChecksUseTheLoginPolicyAndAreSharedAcrossCaseAndWhitespaceOfTheAccount() {
        limiter.checkLogin("203.0.113.7", "Alice@Example.test");
        limiter.checkLogin("203.0.113.7", "  alice@example.TEST ");

        assertThat(keys.get(0)).isEqualTo(keys.get(1));
        assertThat(policies).containsOnly(login);
    }

    @Test
    void loginKeysDifferPerAddressAndPerAccountAndHideTheirParts() {
        limiter.checkLogin("203.0.113.7", "alice@example.test");
        limiter.checkLogin("203.0.113.8", "alice@example.test");
        limiter.checkLogin("203.0.113.7", "bob@example.test");

        assertThat(keys).doesNotHaveDuplicates();
        assertThat(keys.get(0)).matches("login:[0-9a-f]{64}");
        assertThat(keys.get(0)).doesNotContain("alice").doesNotContain("203.0.113.7");
    }

    @Test
    void missingInputsStillProduceUsableKeys() {
        limiter.checkApi(null);
        limiter.checkLogin("", null);

        assertThat(keys.get(0)).isEqualTo("api:unknown");
        assertThat(keys.get(1)).matches("login:[0-9a-f]{64}");
    }

    @Test
    void decisionFromTheStoreIsReturnedUnchanged() {
        RateLimitStore denying = (key, policy) -> RateLimitStore.Decision.denied(2500);

        RateLimitStore.Decision decision = new TokenBucketRateLimiter(denying, api, login).checkApi("1.2.3.4");

        assertThat(decision.allowed()).isFalse();
        assertThat(decision.retryAfterSeconds()).isEqualTo(3);
    }

    @Test
    void allowAllNeverLimits() {
        assertThat(RateLimiter.ALLOW_ALL.checkApi("1.2.3.4").allowed()).isTrue();
        assertThat(RateLimiter.ALLOW_ALL.checkLogin("1.2.3.4", "a@example.test").allowed()).isTrue();
    }

    @Test
    void invalidPoliciesAreRejected() {
        assertThatThrownBy(() -> new RateLimitStore.Policy(0, 1, Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RateLimitStore.Policy(1, 0, Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RateLimitStore.Policy(1, 1, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RateLimitStore.Policy(1, 1, null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}