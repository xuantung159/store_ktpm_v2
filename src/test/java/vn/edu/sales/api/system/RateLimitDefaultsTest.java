package vn.edu.sales.api.system;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestExecutionListeners;
import org.springframework.test.context.support.DependencyInjectionTestExecutionListener;
import org.springframework.test.web.servlet.MockMvc;
import vn.edu.sales.application.port.out.RateLimitStore;
import vn.edu.sales.application.port.out.RateLimiter;
import vn.edu.sales.infrastructure.ratelimit.MemoryRateLimitStore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** With no rate-limit properties the application must behave exactly like Phase 1. */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:c34-rate-limit-defaults;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "app.seed.enabled=false"
})
@AutoConfigureMockMvc
@TestExecutionListeners(DependencyInjectionTestExecutionListener.class)
class RateLimitDefaultsTest {
    @Autowired RateLimiter limiter;
    @Autowired RateLimitStore store;
    @Autowired MockMvc mvc;

    @Test
    void rateLimitingIsOffByDefault() throws Exception {
        assertThat(limiter).isSameAs(RateLimiter.ALLOW_ALL);
        assertThat(store).isInstanceOf(MemoryRateLimitStore.class);
        for (int i = 0; i < 300; i++) {
            mvc.perform(get("/api/products")).andExpect(status().isOk());
        }
    }
}