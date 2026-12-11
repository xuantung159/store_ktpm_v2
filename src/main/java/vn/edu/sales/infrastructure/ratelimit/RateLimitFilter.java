package vn.edu.sales.infrastructure.ratelimit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.filter.OncePerRequestFilter;
import vn.edu.sales.application.port.out.RateLimitStore;
import vn.edu.sales.application.port.out.RateLimiter;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Applies the rate limits before authentication so rejected requests never reach the database.
 * <ul>
 *   <li>Every {@code /api/**} call spends one token of the client-address bucket.</li>
 *   <li>{@code POST /api/auth/login} also spends one token of the strict (address, account) bucket.</li>
 * </ul>
 * With {@link RateLimiter#ALLOW_ALL} the filter does nothing and does not touch the request body.
 */
public class RateLimitFilter extends OncePerRequestFilter {
    private static final Logger log = LoggerFactory.getLogger(RateLimitFilter.class);

    private static final String API_PREFIX = "/api/";
    private static final String HEALTH_PATH = "/api/health";
    private static final String LOGIN_PATH = "/api/auth/login";
    private static final String FORWARDED_FOR = "X-Forwarded-For";
    private static final String NO_ACCOUNT = "-";
    private static final int MAX_LOGIN_BODY_BYTES = 4096;
    private static final int MAX_ACCOUNT_LENGTH = 190;
    private static final Pattern SAFE_ADDRESS = Pattern.compile("^[0-9A-Za-z:.%_-]{1,64}$");

    private final RateLimiter limiter;
    private final ObjectMapper json;
    private final boolean trustForwardedFor;

    /**
     * @param trustForwardedFor read the client address from X-Forwarded-For. Enable it only behind a
     *                          reverse proxy that appends the address it saw: the last entry is used because
     *                          earlier entries can be forged by the client.
     */
    public RateLimitFilter(RateLimiter limiter, ObjectMapper json, boolean trustForwardedFor) {
        this.limiter = limiter;
        this.json = json;
        this.trustForwardedFor = trustForwardedFor;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (limiter == RateLimiter.ALLOW_ALL) return true;
        String path = request.getRequestURI();
        return !path.startsWith(API_PREFIX) || path.equals(HEALTH_PATH)
                || "OPTIONS".equalsIgnoreCase(request.getMethod());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String clientIp = clientAddress(request);

        RateLimitStore.Decision api = limiter.checkApi(clientIp);
        if (!api.allowed()) {
            log.debug("API rate limit exceeded for {}", clientIp);
            reject(request, response, HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_REQUESTS",
                    "Quá nhiều yêu cầu; vui lòng thử lại sau " + api.retryAfterSeconds() + " giây",
                    api.retryAfterSeconds());
            return;
        }

        HttpServletRequest downstream = request;
        if ("POST".equalsIgnoreCase(request.getMethod()) && LOGIN_PATH.equals(request.getRequestURI())) {
            byte[] body = readLimitedBody(request);
            if (body == null) {
                reject(request, response, HttpStatus.PAYLOAD_TOO_LARGE, "PAYLOAD_TOO_LARGE",
                        "Nội dung yêu cầu quá lớn", 0);
                return;
            }
            downstream = new CachedBodyRequest(request, body);
            RateLimitStore.Decision login = limiter.checkLogin(clientIp, accountOf(body));
            if (!login.allowed()) {
                log.debug("Login rate limit exceeded for {}", clientIp);
                reject(request, response, HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_ATTEMPTS",
                        "Đăng nhập quá nhiều lần; vui lòng thử lại sau " + login.retryAfterSeconds() + " giây",
                        login.retryAfterSeconds());
                return;
            }
        }
        chain.doFilter(downstream, response);
    }

    private String clientAddress(HttpServletRequest request) {
        if (trustForwardedFor) {
            String forwarded = request.getHeader(FORWARDED_FOR);
            if (forwarded != null && !forwarded.isBlank()) {
                String last = forwarded.substring(forwarded.lastIndexOf(',') + 1).trim();
                if (SAFE_ADDRESS.matcher(last).matches()) return last.toLowerCase(Locale.ROOT);
            }
        }
        String remote = request.getRemoteAddr();
        return remote != null && SAFE_ADDRESS.matcher(remote).matches() ? remote.toLowerCase(Locale.ROOT) : "unknown";
    }

    /** Returns null when the body is larger than any real login request. */
    private static byte[] readLimitedBody(HttpServletRequest request) throws IOException {
        byte[] body = request.getInputStream().readNBytes(MAX_LOGIN_BODY_BYTES + 1);
        return body.length > MAX_LOGIN_BODY_BYTES ? null : body;
    }

    private String accountOf(byte[] body) {
        try {
            JsonNode root = json.readTree(body);
            JsonNode email = root == null ? null : root.path("email");
            if (email != null && email.isTextual()) {
                String normalized = email.asText().trim().toLowerCase(Locale.ROOT);
                if (!normalized.isEmpty() && normalized.length() <= MAX_ACCOUNT_LENGTH) return normalized;
            }
        } catch (IOException malformedJson) {
            // The controller answers 400 for this request; here it is limited by address only.
        }
        return NO_ACCOUNT;
    }

    private void reject(HttpServletRequest request, HttpServletResponse response, HttpStatus status,
                        String code, String message, long retryAfterSeconds) throws IOException {
        response.setStatus(status.value());
        if (retryAfterSeconds > 0) response.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfterSeconds));
        response.setContentType("application/json;charset=UTF-8");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Instant.now().toString());
        body.put("status", status.value());
        body.put("code", code);
        body.put("message", message);
        body.put("path", request.getRequestURI());
        body.put("fields", null);
        json.writeValue(response.getWriter(), body);
    }

    private static final class CachedBodyRequest extends HttpServletRequestWrapper {
        private final byte[] body;

        CachedBodyRequest(HttpServletRequest request, byte[] body) {
            super(request);
            this.body = body;
        }

        @Override
        public ServletInputStream getInputStream() {
            ByteArrayInputStream source = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override
                public boolean isFinished() {
                    return source.available() == 0;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener listener) {
                    throw new UnsupportedOperationException("Asynchronous reads are not supported");
                }

                @Override
                public int read() {
                    return source.read();
                }

                @Override
                public int read(byte[] target, int offset, int length) {
                    return source.read(target, offset, length);
                }
            };
        }

        @Override
        public BufferedReader getReader() {
            Charset charset = StandardCharsets.UTF_8;
            if (getCharacterEncoding() != null) {
                try {
                    charset = Charset.forName(getCharacterEncoding());
                } catch (IllegalArgumentException unknownCharset) {
                    // Keep UTF-8 when the declared encoding is not supported by this JVM.
                }
            }
            return new BufferedReader(new InputStreamReader(getInputStream(), charset));
        }
    }
}