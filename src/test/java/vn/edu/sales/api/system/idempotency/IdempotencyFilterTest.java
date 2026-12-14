package vn.edu.sales.api.system.idempotency;

import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import vn.edu.sales.application.port.out.IdempotencyStore;
import vn.edu.sales.application.port.out.TransactionRunner;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.domain.exception.ServiceUnavailableException;
import vn.edu.sales.domain.model.Role;
import vn.edu.sales.domain.model.User;
import vn.edu.sales.domain.model.UserStatus;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class IdempotencyFilterTest {
    private static final String ORDER_BODY = "{\"recipientName\":\"A\",\"items\":[{\"productId\":1,\"quantity\":1}]}";
    private static final String OTHER_BODY = "{\"recipientName\":\"A\",\"items\":[{\"productId\":1,\"quantity\":2}]}";

    private final UserRepository users = mock(UserRepository.class);
    private final InMemoryStore store = new InMemoryStore();
    private final AtomicInteger chainCalls = new AtomicInteger();
    private final AtomicReference<String> bodySeenByController = new AtomicReference<>();
    private IdempotencyFilter filter;

    @BeforeEach
    void setUp() {
        TransactionRunner transactions = new TransactionRunner() {
            @Override
            public <T> T execute(Supplier<T> work) {
                return work.get();
            }
        };
        when(users.findByEmail("customer@example.com")).thenReturn(Optional.of(
                new User(3L, "customer@example.com", "hash", "Customer", Role.CUSTOMER, UserStatus.ACTIVE, null)));
        SecurityContextHolder.getContext().setAuthentication(
                new TestingAuthenticationToken("customer@example.com", null, "ROLE_CUSTOMER"));
        filter = new IdempotencyFilter(store, users, transactions, Duration.ofHours(24), Duration.ofMinutes(2),
                java.time.Clock.systemUTC());
    }

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    private MockHttpServletResponse send(IdempotencyFilter target, String key, String body, int chainStatus,
                                         String chainBody) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/orders");
        request.setContentType("application/json");
        request.setContent(body.getBytes(StandardCharsets.UTF_8));
        if (key != null) request.addHeader("Idempotency-Key", key);
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = (req, res) -> {
            chainCalls.incrementAndGet();
            bodySeenByController.set(new String(req.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
            HttpServletResponse http = (HttpServletResponse) res;
            http.setStatus(chainStatus);
            http.setContentType("application/json");
            http.getOutputStream().write(chainBody.getBytes(StandardCharsets.UTF_8));
        };
        target.doFilter(request, response, chain);
        return response;
    }

    @Test
    void featureFlagOffUsesNullObjectAndPassesThrough() throws Exception {
        IdempotencyFilter off = new IdempotencyFilter(IdempotencyStore.NOOP, users,
                new TransactionRunner() {
                    @Override
                    public <T> T execute(Supplier<T> work) {
                        return work.get();
                    }
                }, Duration.ofHours(24), Duration.ofMinutes(2), java.time.Clock.systemUTC());

        MockHttpServletResponse first = send(off, "key-1", ORDER_BODY, 201, "{\"id\":1}");
        MockHttpServletResponse second = send(off, "key-1", ORDER_BODY, 201, "{\"id\":2}");

        assertThat(chainCalls.get()).isEqualTo(2);
        assertThat(first.getContentAsString()).isEqualTo("{\"id\":1}");
        assertThat(second.getContentAsString()).isEqualTo("{\"id\":2}");
        assertThat(store.entries).isEmpty();
    }

    @Test
    void requestWithoutKeyIsProcessedNormally() throws Exception {
        MockHttpServletResponse response = send(filter, null, ORDER_BODY, 201, "{\"id\":1}");

        assertThat(response.getStatus()).isEqualTo(201);
        assertThat(chainCalls.get()).isEqualTo(1);
        assertThat(store.entries).isEmpty();
    }

    @Test
    void newKeyIsProcessedOnceAndTheResponseIsStored() throws Exception {
        MockHttpServletResponse response = send(filter, "key-1", ORDER_BODY, 201, "{\"id\":1}");

        assertThat(response.getStatus()).isEqualTo(201);
        assertThat(response.getContentAsString()).isEqualTo("{\"id\":1}");
        assertThat(chainCalls.get()).isEqualTo(1);
        assertThat(bodySeenByController.get()).isEqualTo(ORDER_BODY);
        assertThat(store.entries).hasSize(1);
        InMemoryStore.Entry entry = store.entries.values().iterator().next();
        assertThat(entry.status()).isEqualTo("COMPLETED");
        assertThat(entry.responseStatus()).isEqualTo(201);
        assertThat(entry.body()).isEqualTo("{\"id\":1}");
    }

    @Test
    void sameKeyAndSameBodyReplaysTheOriginalResponseWithoutCreatingAnotherOrder() throws Exception {
        send(filter, "key-1", ORDER_BODY, 201, "{\"id\":1}");

        MockHttpServletResponse replay = send(filter, "key-1", ORDER_BODY, 201, "{\"id\":2}");

        assertThat(chainCalls.get()).isEqualTo(1);
        assertThat(replay.getStatus()).isEqualTo(201);
        assertThat(replay.getContentAsString()).isEqualTo("{\"id\":1}");
        assertThat(replay.getHeader("Idempotent-Replayed")).isEqualTo("true");
    }

    @Test
    void sameKeyWithDifferentBodyIsUnprocessableEntity() throws Exception {
        send(filter, "key-1", ORDER_BODY, 201, "{\"id\":1}");

        MockHttpServletResponse response = send(filter, "key-1", OTHER_BODY, 201, "{\"id\":2}");

        assertThat(response.getStatus()).isEqualTo(422);
        assertThat(response.getContentAsString()).contains("IDEMPOTENCY_KEY_REUSED");
        assertThat(chainCalls.get()).isEqualTo(1);
    }

    @Test
    void sameKeyWhileStillProcessingIsConflict() throws Exception {
        store.forced = IdempotencyStore.Kind.IN_PROGRESS;

        MockHttpServletResponse response = send(filter, "key-1", ORDER_BODY, 201, "{\"id\":1}");

        assertThat(response.getStatus()).isEqualTo(409);
        assertThat(response.getContentAsString()).contains("IDEMPOTENCY_IN_PROGRESS");
        assertThat(chainCalls.get()).isZero();
    }

    @Test
    void failedResponseIsNotStoredSoTheClientMayRetryWithTheSameKey() throws Exception {
        MockHttpServletResponse failed = send(filter, "key-1", ORDER_BODY, 409, "{\"code\":\"BUSINESS_CONFLICT\"}");

        assertThat(failed.getStatus()).isEqualTo(409);
        assertThat(failed.getContentAsString()).isEqualTo("{\"code\":\"BUSINESS_CONFLICT\"}");
        assertThat(store.entries).isEmpty();
        assertThat(store.abandoned).isEqualTo(1);

        MockHttpServletResponse retry = send(filter, "key-1", ORDER_BODY, 201, "{\"id\":1}");

        assertThat(retry.getStatus()).isEqualTo(201);
        assertThat(chainCalls.get()).isEqualTo(2);
        assertThat(store.entries).hasSize(1);
    }

    @Test
    void sameKeyFromAnotherUserIsIndependent() throws Exception {
        send(filter, "key-1", ORDER_BODY, 201, "{\"id\":1}");
        when(users.findByEmail("other@example.com")).thenReturn(Optional.of(
                new User(4L, "other@example.com", "hash", "Other", Role.CUSTOMER, UserStatus.ACTIVE, null)));
        SecurityContextHolder.getContext().setAuthentication(
                new TestingAuthenticationToken("other@example.com", null, "ROLE_CUSTOMER"));

        MockHttpServletResponse response = send(filter, "key-1", ORDER_BODY, 201, "{\"id\":2}");

        assertThat(response.getContentAsString()).isEqualTo("{\"id\":2}");
        assertThat(chainCalls.get()).isEqualTo(2);
        assertThat(store.entries).hasSize(2);
    }

    @Test
    void serviceUnavailableFromDatabaseCircuitBreakerReturns503WithRetryAfter() throws Exception {
        IdempotencyStore failingStore = new IdempotencyStore() {
            @Override public boolean enabled() { return true; }
            @Override public Outcome begin(Long userId, String key, String requestHash, Instant leaseUntil) {
                throw new ServiceUnavailableException("DB breaker open", 15);
            }
            @Override public void complete(Long userId, String key, int responseStatus, String responseBody, Instant expiresAt) {}
            @Override public void abandon(Long userId, String key) {}
            @Override public int deleteExpired(Instant now) { return 0; }
        };
        IdempotencyFilter guardedFilter = new IdempotencyFilter(failingStore, users,
                new TransactionRunner() {
                    @Override public <T> T execute(Supplier<T> work) { return work.get(); }
                }, Duration.ofHours(24), Duration.ofMinutes(2), java.time.Clock.systemUTC());

        MockHttpServletResponse response = send(guardedFilter, "key-cb", ORDER_BODY, 201, "{\"id\":1}");

        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(response.getHeader("Retry-After")).isEqualTo("15");
        assertThat(response.getContentAsString()).contains("SERVICE_UNAVAILABLE");
        assertThat(chainCalls.get()).isZero();
    }

    /** Bản giả trong bộ nhớ, cùng ngữ nghĩa với JdbcIdempotencyStore. */
    private static final class InMemoryStore implements IdempotencyStore {
        record Entry(String hash, String status, int responseStatus, String body) {
        }

        final Map<String, Entry> entries = new HashMap<>();
        Kind forced;
        int abandoned;

        @Override
        public boolean enabled() {
            return true;
        }

        @Override
        public Outcome begin(Long userId, String key, String requestHash, Instant leaseUntil) {
            if (forced != null) return Outcome.of(forced);
            String id = userId + ":" + key;
            Entry existing = entries.get(id);
            if (existing == null) {
                entries.put(id, new Entry(requestHash, "PROCESSING", 0, null));
                return Outcome.of(Kind.NEW);
            }
            if (!existing.hash().equals(requestHash)) return Outcome.of(Kind.MISMATCH);
            if ("COMPLETED".equals(existing.status())) {
                return new Outcome(Kind.REPLAY, existing.responseStatus(), existing.body());
            }
            return Outcome.of(Kind.IN_PROGRESS);
        }

        @Override
        public void complete(Long userId, String key, int responseStatus, String responseBody, Instant expiresAt) {
            String id = userId + ":" + key;
            entries.put(id, new Entry(entries.get(id).hash(), "COMPLETED", responseStatus, responseBody));
        }

        @Override
        public void abandon(Long userId, String key) {
            abandoned++;
            entries.remove(userId + ":" + key);
        }

        @Override
        public int deleteExpired(Instant now) {
            return 0;
        }
    }
}