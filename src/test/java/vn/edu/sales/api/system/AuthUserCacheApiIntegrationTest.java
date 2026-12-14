package vn.edu.sales.api.system;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestExecutionListeners;
import org.springframework.test.context.support.DependencyInjectionTestExecutionListener;
import org.springframework.test.web.servlet.MockMvc;
import vn.edu.sales.application.port.out.AuthUserCache;
import vn.edu.sales.application.port.out.PasswordHasher;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.domain.model.AuthIdentity;
import vn.edu.sales.domain.model.Role;
import vn.edu.sales.domain.model.User;
import vn.edu.sales.domain.model.UserStatus;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AUTH_USER_CACHE_ENABLED=true through the real security chain, with an in-memory cache standing in for Redis.
 * Each test creates its own accounts because the Spring context (and the cache) lives across tests.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:c35-auth-cache;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "app.seed.enabled=false",
        "app.cache.auth-user.enabled=true"
})
@AutoConfigureMockMvc
@Import(AuthUserCacheApiIntegrationTest.CacheConfig.class)
@TestExecutionListeners(DependencyInjectionTestExecutionListener.class)
class AuthUserCacheApiIntegrationTest {
    private static final String PASSWORD = "OldPassword@123";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserRepository users;
    @Autowired PasswordHasher passwords;
    @Autowired RecordingCache cache;

    @BeforeEach
    void resetCounters() {
        cache.resetCounters();
    }

    private Long createUser(String email, Role role) {
        return users.save(new User(null, email, passwords.hash(PASSWORD), "Cache test", role,
                UserStatus.ACTIVE, null)).id();
    }

    private String login(String email) throws Exception {
        var result = mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("email", email, "password", PASSWORD))))
                .andExpect(status().isOk()).andReturn();
        return "Bearer " + json.readTree(result.getResponse().getContentAsString()).path("accessToken").asText();
    }

    @Test
    void requestsAreServedFromTheCacheUntilTheEntryIsEvicted() throws Exception {
        createUser("cache-ttl@example.test", Role.CUSTOMER);
        String token = login("cache-ttl@example.test");
        cache.resetCounters();

        mvc.perform(get("/api/cart").header("Authorization", token)).andExpect(status().isOk());
        assertThat(cache.puts.get()).isEqualTo(1);

        // Changed behind the repository's back, so only the cache entry can still say ACTIVE.
        jdbc.update("UPDATE users SET status='LOCKED' WHERE email=?", "cache-ttl@example.test");
        mvc.perform(get("/api/cart").header("Authorization", token)).andExpect(status().isOk());
        assertThat(cache.puts.get()).isEqualTo(1);

        cache.evict("cache-ttl@example.test"); // what the TTL does after a short time
        mvc.perform(get("/api/cart").header("Authorization", token)).andExpect(status().isUnauthorized());
    }

    @Test
    void servicesReuseTheIdentityTheFilterAlreadyVerified() throws Exception {
        createUser("cache-reuse@example.test", Role.CUSTOMER);
        String token = login("cache-reuse@example.test");
        cache.resetCounters();

        mvc.perform(get("/api/cart").header("Authorization", token)).andExpect(status().isOk());

        // One lookup for the whole request: the filter asked the cache, CartService did not ask again.
        assertThat(cache.gets.get()).isEqualTo(1);
    }

    @Test
    void lockingTakesEffectOnTheNextRequestEvenThoughTheUserWasCached() throws Exception {
        createUser("cache-admin@example.test", Role.ADMIN);
        Long targetId = createUser("cache-lock@example.test", Role.CUSTOMER);
        String admin = login("cache-admin@example.test");
        String customer = login("cache-lock@example.test");
        mvc.perform(get("/api/cart").header("Authorization", customer)).andExpect(status().isOk());
        assertThat(cache.entries).containsKey("cache-lock@example.test");

        mvc.perform(patch("/api/admin/users/{id}/status", targetId).header("Authorization", admin)
                .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"LOCKED\"}")).andExpect(status().isOk());

        assertThat(cache.entries).doesNotContainKey("cache-lock@example.test");
        mvc.perform(get("/api/cart").header("Authorization", customer)).andExpect(status().isUnauthorized());
    }

    @Test
    void changingThePasswordRejectsTheOldTokenOnTheNextRequest() throws Exception {
        createUser("cache-password@example.test", Role.CUSTOMER);
        String oldToken = login("cache-password@example.test");
        mvc.perform(get("/api/users/me").header("Authorization", oldToken)).andExpect(status().isOk());
        assertThat(cache.entries).containsKey("cache-password@example.test");

        mvc.perform(post("/api/users/me/password").header("Authorization", oldToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("currentPassword", PASSWORD,
                                "newPassword", "NewPassword@456"))))
                .andExpect(status().isNoContent());

        mvc.perform(get("/api/users/me").header("Authorization", oldToken)).andExpect(status().isUnauthorized());
    }

    @Test
    void adminRevokeTokensAndRoleChangeEvictCachedIdentityImmediately() throws Exception {
        createUser("cache-admin-rbac@example.test", Role.ADMIN);
        Long targetId = createUser("cache-rbac-target@example.test", Role.CUSTOMER);
        String admin = login("cache-admin-rbac@example.test");
        String target = login("cache-rbac-target@example.test");
        mvc.perform(get("/api/cart").header("Authorization", target)).andExpect(status().isOk());
        assertThat(cache.entries).containsKey("cache-rbac-target@example.test");

        mvc.perform(post("/api/admin/users/{id}/revoke-tokens", targetId).header("Authorization", admin))
                .andExpect(status().isNoContent());

        assertThat(cache.entries).doesNotContainKey("cache-rbac-target@example.test");
        mvc.perform(get("/api/cart").header("Authorization", target)).andExpect(status().isUnauthorized());

        String fresh = login("cache-rbac-target@example.test");
        mvc.perform(get("/api/cart").header("Authorization", fresh)).andExpect(status().isOk());
        assertThat(cache.entries).containsKey("cache-rbac-target@example.test");

        mvc.perform(patch("/api/admin/users/{id}/role", targetId).header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"role\":\"STAFF\"}"))
                .andExpect(status().isOk());

        assertThat(cache.entries).doesNotContainKey("cache-rbac-target@example.test");
        mvc.perform(get("/api/cart").header("Authorization", fresh)).andExpect(status().isUnauthorized());
    }

    @TestConfiguration
    static class CacheConfig {
        @Bean
        @Primary
        RecordingCache recordingAuthUserCache() {
            return new RecordingCache();
        }
    }

    static final class RecordingCache implements AuthUserCache {
        final Map<String, AuthIdentity> entries = new ConcurrentHashMap<>();
        final AtomicInteger gets = new AtomicInteger();
        final AtomicInteger puts = new AtomicInteger();

        void resetCounters() {
            gets.set(0);
            puts.set(0);
        }

        @Override public Optional<AuthIdentity> get(String email) {
            gets.incrementAndGet();
            return Optional.ofNullable(entries.get(email));
        }

        @Override public void put(AuthIdentity identity) {
            puts.incrementAndGet();
            entries.put(identity.email().toLowerCase(), identity);
        }

        @Override public void evict(String email) {
            entries.remove(email);
        }
    }
}