package vn.edu.sales.api;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestExecutionListeners;
import org.springframework.test.context.support.DependencyInjectionTestExecutionListener;
import org.springframework.test.web.servlet.MockMvc;
import vn.edu.sales.config.ResilienceConfig;

import static org.hamcrest.Matchers.notNullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:cb-api-test;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "app.seed.enabled=true"
})
@AutoConfigureMockMvc
@TestExecutionListeners(DependencyInjectionTestExecutionListener.class)
class CircuitBreakerApiIntegrationTest {
    @Autowired private MockMvc mvc;
    @Autowired private CircuitBreakerRegistry registry;

    @AfterEach
    void resetCircuitBreakers() {
        registry.getAllCircuitBreakers().forEach(CircuitBreaker::reset);
    }

    @Test
    void actuatorHealthIsPublicAndCircuitBreakersEndpointRequiresAdmin() throws Exception {
        mvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));

        mvc.perform(get("/actuator/circuitbreakers"))
                .andExpect(status().isUnauthorized());

        String adminToken = loginAdmin();
        mvc.perform(get("/actuator/circuitbreakers")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.circuitBreakers.productCache.state").value("CLOSED"))
                .andExpect(jsonPath("$.circuitBreakers.database.state").value("CLOSED"));
    }

    @Test
    void openDatabaseCircuitBreakerReturns503WithRetryAfterOnPublicAndAuthenticatedRoutes() throws Exception {
        String adminToken = loginAdmin();
        CircuitBreaker dbBreaker = registry.circuitBreaker(ResilienceConfig.DATABASE_BREAKER);

        dbBreaker.transitionToOpenState();

        // Public product endpoint -> 503 SERVICE_UNAVAILABLE + Retry-After
        mvc.perform(get("/api/products"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().exists(HttpHeaders.RETRY_AFTER))
                .andExpect(jsonPath("$.status").value(503))
                .andExpect(jsonPath("$.code").value("SERVICE_UNAVAILABLE"))
                .andExpect(jsonPath("$.path").value("/api/products"));

        // Keyset search endpoint (hits LikeProductSearchStrategy.searchAfter) -> 503 SERVICE_UNAVAILABLE + Retry-After
        mvc.perform(get("/api/products/search").param("afterId", "10").param("size", "5"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().exists(HttpHeaders.RETRY_AFTER))
                .andExpect(jsonPath("$.status").value(503))
                .andExpect(jsonPath("$.code").value("SERVICE_UNAVAILABLE"))
                .andExpect(jsonPath("$.path").value("/api/products/search"));

        // Authenticated endpoint (hits JwtAuthenticationFilter) -> 503 SERVICE_UNAVAILABLE + Retry-After
        mvc.perform(get("/api/users/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().exists(HttpHeaders.RETRY_AFTER))
                .andExpect(jsonPath("$.status").value(503))
                .andExpect(jsonPath("$.code").value("SERVICE_UNAVAILABLE"))
                .andExpect(jsonPath("$.path").value("/api/users/me"));

        // Actuator health reports DOWN while database circuit breaker is OPEN
        mvc.perform(get("/actuator/health"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value("DOWN"));

        // Reset -> APIs recover immediately
        dbBreaker.reset();
        mvc.perform(get("/api/products"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", notNullValue()));
    }

    private String loginAdmin() throws Exception {
        String body = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"admin@example.com\",\"password\":\"Admin@123\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return com.fasterxml.jackson.databind.json.JsonMapper.builder().build()
                .readTree(body).path("accessToken").asText();
    }
}
