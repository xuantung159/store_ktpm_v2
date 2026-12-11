package vn.edu.sales.infrastructure.ratelimit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import vn.edu.sales.application.port.out.RateLimitStore;
import vn.edu.sales.application.port.out.RateLimiter;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class RateLimitFilterTest {
    private static final String LOGIN_BODY = "{\"email\":\" Alice@Example.TEST \",\"password\":\"WrongPassword@123\"}";

    private final ObjectMapper json = new ObjectMapper();
    private final ScriptedLimiter limiter = new ScriptedLimiter();
    private final RateLimitFilter filter = new RateLimitFilter(limiter, json, false);
    private final MockHttpServletResponse response = new MockHttpServletResponse();
    private final MockFilterChain chain = new MockFilterChain();

    @Test
    void allowedRequestContinuesTheChainAndSpendsOneApiToken() throws Exception {
        MockHttpServletRequest request = request("GET", "/api/products");

        filter.doFilter(request, response, chain);

        assertThat(chain.getRequest()).isNotNull();
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(limiter.calls).containsExactly("api:10.0.0.1");
    }

    @Test
    void rejectedApiRequestGets429WithRetryAfterAndTheStandardErrorEnvelope() throws Exception {
        limiter.api = RateLimitStore.Decision.denied(2500);

        filter.doFilter(request("GET", "/api/products"), response, chain);

        assertThat(chain.getRequest()).isNull();
        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(response.getHeader("Retry-After")).isEqualTo("3");
        JsonNode error = json.readTree(response.getContentAsString(StandardCharsets.UTF_8));
        assertThat(error.path("status").asInt()).isEqualTo(429);
        assertThat(error.path("code").asText()).isEqualTo("TOO_MANY_REQUESTS");
        assertThat(error.path("path").asText()).isEqualTo("/api/products");
        assertThat(error.path("message").asText()).isNotBlank();
        assertThat(error.path("timestamp").asText()).isNotBlank();
        assertThat(error.has("fields")).isTrue();
    }

    @Test
    void healthChecksNonApiPathsAndPreflightsAreNeverLimited() throws Exception {
        limiter.api = RateLimitStore.Decision.denied(1000);

        for (MockHttpServletRequest request : List.of(request("GET", "/api/health"),
                request("GET", "/swagger-ui/index.html"), request("OPTIONS", "/api/products"))) {
            MockFilterChain each = new MockFilterChain();
            filter.doFilter(request, new MockHttpServletResponse(), each);
            assertThat(each.getRequest()).isNotNull();
        }
        assertThat(limiter.calls).isEmpty();
    }

    @Test
    void allowAllLimiterLeavesEveryRequestUntouched() throws Exception {
        RateLimitFilter disabled = new RateLimitFilter(RateLimiter.ALLOW_ALL, json, true);
        MockHttpServletRequest request = login(LOGIN_BODY);

        disabled.doFilter(request, response, chain);

        assertThat(chain.getRequest()).isSameAs(request);
        assertThat(request.getInputStream().readAllBytes()).isEqualTo(LOGIN_BODY.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void loginIsLimitedByNormalizedAccountAndTheControllerCanStillReadTheBody() throws Exception {
        filter.doFilter(login(LOGIN_BODY), response, chain);

        assertThat(limiter.calls).containsExactly("api:10.0.0.1", "login:10.0.0.1:alice@example.test");
        assertThat(chain.getRequest().getInputStream().readAllBytes())
                .isEqualTo(LOGIN_BODY.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void rejectedLoginGets429WithTheAttemptsCodeAndNeverReachesTheController() throws Exception {
        limiter.login = RateLimitStore.Decision.denied(180_000);

        filter.doFilter(login(LOGIN_BODY), response, chain);

        assertThat(chain.getRequest()).isNull();
        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(response.getHeader("Retry-After")).isEqualTo("180");
        assertThat(json.readTree(response.getContentAsString(StandardCharsets.UTF_8)).path("code").asText())
                .isEqualTo("TOO_MANY_ATTEMPTS");
    }

    @Test
    void loginWithoutAReadableEmailIsLimitedByAddressOnly() throws Exception {
        for (String body : new String[]{"{", "[]", "{\"email\":5}", "{\"password\":\"x\"}", ""}) {
            limiter.calls.clear();
            filter.doFilter(login(body), new MockHttpServletResponse(), new MockFilterChain());
            assertThat(limiter.calls).containsExactly("api:10.0.0.1", "login:10.0.0.1:-");
        }
    }

    @Test
    void oversizedLoginBodyIsRejectedWith413() throws Exception {
        filter.doFilter(login("{\"email\":\"" + "a".repeat(5000) + "\"}"), response, chain);

        assertThat(response.getStatus()).isEqualTo(413);
        assertThat(chain.getRequest()).isNull();
        assertThat(limiter.calls).containsExactly("api:10.0.0.1");
    }

    @Test
    void forwardedForIsIgnoredUnlessTheProxyIsTrusted() throws Exception {
        MockHttpServletRequest request = request("GET", "/api/products");
        request.addHeader("X-Forwarded-For", "6.6.6.6");

        filter.doFilter(request, response, chain);

        assertThat(limiter.calls).containsExactly("api:10.0.0.1");
    }

    @Test
    void trustedForwardedForUsesTheEntryAppendedByTheProxy() throws Exception {
        RateLimitFilter trusting = new RateLimitFilter(limiter, json, true);
        MockHttpServletRequest forged = request("GET", "/api/products");
        forged.addHeader("X-Forwarded-For", "6.6.6.6, 203.0.113.9");
        MockHttpServletRequest garbage = request("GET", "/api/products");
        garbage.addHeader("X-Forwarded-For", "203.0.113.9, not an address!");
        MockHttpServletRequest absent = request("GET", "/api/products");

        for (MockHttpServletRequest request : List.of(forged, garbage, absent)) {
            trusting.doFilter(request, new MockHttpServletResponse(), new MockFilterChain());
        }

        assertThat(limiter.calls).containsExactly("api:203.0.113.9", "api:10.0.0.1", "api:10.0.0.1");
    }

    private static MockHttpServletRequest request(String method, String path) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        request.setRemoteAddr("10.0.0.1");
        return request;
    }

    private static MockHttpServletRequest login(String body) {
        MockHttpServletRequest request = request("POST", "/api/auth/login");
        request.setContentType("application/json");
        request.setContent(body.getBytes(StandardCharsets.UTF_8));
        return request;
    }

    private static final class ScriptedLimiter implements RateLimiter {
        final List<String> calls = new ArrayList<>();
        RateLimitStore.Decision api = RateLimitStore.Decision.ALLOWED;
        RateLimitStore.Decision login = RateLimitStore.Decision.ALLOWED;

        @Override
        public RateLimitStore.Decision checkApi(String clientIp) {
            calls.add("api:" + clientIp);
            return api;
        }

        @Override
        public RateLimitStore.Decision checkLogin(String clientIp, String account) {
            calls.add("login:" + clientIp + ":" + account);
            return login;
        }
    }
}