package vn.edu.sales.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:monitoring-api-test;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "app.seed.enabled=true",
        "app.monitoring.environment=test"
})
@AutoConfigureMockMvc
@TestExecutionListeners(DependencyInjectionTestExecutionListener.class)
class MonitoringActuatorIntegrationTest {
    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private CircuitBreakerRegistry circuitBreakerRegistry;

    @AfterEach
    void resetBreakers() {
        circuitBreakerRegistry.getAllCircuitBreakers().forEach(CircuitBreaker::reset);
    }

    @Test
    void prometheusEndpointExposesHttpJvmHikariResilienceAndBusinessMetrics() throws Exception {
        // 1. Tạo traffic nghiệp vụ: sản phẩm, đăng ký, đăng nhập sai/đúng, tạo đơn, hủy đơn.
        String productsJson = mvc.perform(get("/api/products"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        long productId = objectMapper.readTree(productsJson).path("items").get(0).path("id").asLong();

        String customerEmail = "mon-" + UUID.randomUUID().toString().substring(0, 8) + "@example.com";
        String registerBody = """
                {"fullName":"Monitoring User","email":"%s","password":"MonitorUser@123"}
                """.formatted(customerEmail);
        String registerResp = mvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(registerBody))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        String customerToken = objectMapper.readTree(registerResp).path("accessToken").asText();

        // Failed login
        mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + customerEmail + "\",\"password\":\"WrongPass@123\"}"))
                .andExpect(status().isUnauthorized());

        // Successful login
        mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + customerEmail + "\",\"password\":\"MonitorUser@123\"}"))
                .andExpect(status().isOk());

        // Create order & cancel order
        String orderReq = """
                {"recipientName":"Monitoring User","recipientPhone":"0901234567","shippingAddress":"123 Monitor St","items":[{"productId":%d,"quantity":1}]}
                """.formatted(productId);
        String orderResp = mvc.perform(post("/api/orders")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(orderReq))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        JsonNode orderNode = objectMapper.readTree(orderResp);
        long orderId = orderNode.path("id").asLong();

        mvc.perform(patch("/api/orders/" + orderId + "/cancel")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + customerToken))
                .andExpect(status().isOk());

        // 2. Scrape /actuator/prometheus
        String scrape = mvc.perform(get("/actuator/prometheus"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        // Common tags & core metrics
        assertThat(scrape).contains("application=\"single-store-service\"");
        assertThat(scrape).contains("environment=\"test\"");
        assertThat(scrape).contains("http_server_requests_seconds_bucket{");
        assertThat(scrape).contains("jvm_memory_used_bytes{");
        assertThat(scrape).contains("hikaricp_connections_active{");

        // Resilience4j Circuit Breaker metrics bound to Micrometer
        assertThat(scrape).contains("resilience4j_circuitbreaker_state{");
        assertThat(scrape).contains("name=\"productCache\"");
        assertThat(scrape).contains("name=\"database\"");

        // Custom business metrics
        assertThat(scrape).contains("store_orders_placed_total{");
        assertThat(scrape).contains("store_orders_revenue_vnd_total{");
        assertThat(scrape).contains("store_orders_status_transitions_total{");
        assertThat(scrape).contains("from=\"PENDING\"");
        assertThat(scrape).contains("to=\"CANCELLED\"");
        assertThat(scrape).contains("store_auth_registrations_total{");
        assertThat(scrape).contains("store_auth_login_attempts_total{");
        assertThat(scrape).contains("outcome=\"success\"");
        assertThat(scrape).contains("outcome=\"invalid_credentials\"");
    }

    @Test
    void prometheusRemainsScrapableWhenDatabaseCircuitBreakerIsOpenAndMetricsRequiresAdmin() throws Exception {
        // /actuator/metrics requires ADMIN
        mvc.perform(get("/actuator/metrics"))
                .andExpect(status().isUnauthorized());

        String adminToken = loginAdmin();
        mvc.perform(get("/actuator/metrics")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk());

        // Trip database circuit breaker to OPEN
        CircuitBreaker dbBreaker = circuitBreakerRegistry.circuitBreaker(ResilienceConfig.DATABASE_BREAKER);
        dbBreaker.transitionToOpenState();

        // Prometheus scrape STILL works without touching DB and reports database CB = open (1.0)
        String scrape = mvc.perform(get("/actuator/prometheus"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(scrape).containsPattern(
                "resilience4j_circuitbreaker_state\\{[^}]*name=\"database\"[^}]*state=\"open\"[^}]*}\\s+1\\.0");
    }

    private String loginAdmin() throws Exception {
        String body = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"admin@example.com\",\"password\":\"Admin@123\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(body).path("accessToken").asText();
    }
}
