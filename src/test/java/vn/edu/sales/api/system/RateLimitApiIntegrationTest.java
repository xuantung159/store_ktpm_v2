package vn.edu.sales.api.system;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestExecutionListeners;
import org.springframework.test.context.support.DependencyInjectionTestExecutionListener;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * End-to-end check of the filter, limiter and in-memory store through the real security chain.
 * Redis is not needed. Every test uses its own client address and its own account: the buckets live as long as
 * the Spring context, and AuthService keeps a separate per-account failure counter (5 failures) for that long too.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:c34-rate-limit;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "app.seed.enabled=false",
        "app.rate-limit.backend=memory",
        "app.rate-limit.enabled=true",
        "app.rate-limit.api.capacity=6",
        "app.rate-limit.api.refill-tokens=1",
        "app.rate-limit.api.refill-period=PT1H",
        "app.rate-limit.login.capacity=3",
        "app.rate-limit.login.refill-tokens=1",
        "app.rate-limit.login.refill-period=PT1H"
})
@AutoConfigureMockMvc
@TestExecutionListeners(DependencyInjectionTestExecutionListener.class)
class RateLimitApiIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;

    private static RequestPostProcessor from(String address) {
        return request -> {
            request.setRemoteAddr(address);
            return request;
        };
    }

    private static String loginBody(String email) {
        return "{\"email\":\"" + email + "\",\"password\":\"WrongPassword@123\"}";
    }

    private MvcResult login(String address, String email) throws Exception {
        return mvc.perform(post("/api/auth/login").with(from(address))
                .contentType(MediaType.APPLICATION_JSON).content(loginBody(email))).andReturn();
    }

    @Test
    void generalBucketBlocksOnlyTheAddressThatExhaustedItAndNeverTheHealthCheck() throws Exception {
        for (int i = 0; i < 6; i++) {
            mvc.perform(get("/api/products").with(from("10.34.0.1"))).andExpect(status().isOk());
        }

        var blocked = mvc.perform(get("/api/products").with(from("10.34.0.1")))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After")).andReturn();
        JsonNode error = json.readTree(blocked.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(error.path("code").asText()).isEqualTo("TOO_MANY_REQUESTS");
        assertThat(error.path("path").asText()).isEqualTo("/api/products");
        assertThat(Long.parseLong(blocked.getResponse().getHeader("Retry-After"))).isPositive();

        mvc.perform(get("/api/products").with(from("10.34.0.2"))).andExpect(status().isOk());
        mvc.perform(get("/api/health").with(from("10.34.0.1"))).andExpect(status().isOk());
    }

    @Test
    void loginBucketBlocksTheFourthAttemptForTheSameAccountRegardlessOfCase() throws Exception {
        for (int i = 0; i < 3; i++) {
            assertThat(login("10.34.0.3", "victim-two@example.test").getResponse().getStatus()).isEqualTo(401);
        }

        MvcResult blocked = login("10.34.0.3", "VICTIM-TWO@example.test");

        assertThat(blocked.getResponse().getStatus()).isEqualTo(429);
        assertThat(Long.parseLong(blocked.getResponse().getHeader("Retry-After"))).isPositive();
        JsonNode error = json.readTree(blocked.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(error.path("code").asText()).isEqualTo("TOO_MANY_ATTEMPTS");
        assertThat(error.path("path").asText()).isEqualTo("/api/auth/login");
        assertThat(error.has("fields")).isTrue();
    }

    @Test
    void loginBucketIsPerAccountAndPerAddress() throws Exception {
        for (int i = 0; i < 3; i++) login("10.34.0.4", "victim-three@example.test");

        assertThat(login("10.34.0.4", "someone-else@example.test").getResponse().getStatus()).isEqualTo(401);
        assertThat(login("10.34.0.5", "victim-three@example.test").getResponse().getStatus()).isEqualTo(401);
    }

    @Test
    void controllerStillSeesTheLoginBodyAndAnswers400ForMalformedJson() throws Exception {
        // 401 INVALID_CREDENTIALS (not 400) proves the body survived the filter.
        MvcResult wrongPassword = login("10.34.0.6", "nobody@example.test");
        assertThat(json.readTree(wrongPassword.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("code").asText()).isEqualTo("INVALID_CREDENTIALS");

        mvc.perform(post("/api/auth/login").with(from("10.34.0.6"))
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest());
    }
}