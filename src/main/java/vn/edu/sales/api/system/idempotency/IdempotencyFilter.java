package vn.edu.sales.api.system.idempotency;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingResponseWrapper;
import vn.edu.sales.application.port.out.IdempotencyStore;
import vn.edu.sales.application.port.out.TransactionRunner;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.domain.exception.ServiceUnavailableException;
import vn.edu.sales.domain.model.User;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;

/**
 * Một mắt xích trong chuỗi filter của servlet (Chain of Responsibility) cho POST /api/orders và
 * POST /api/cart/checkout khi request có header Idempotency-Key. Khi IDEMPOTENCY_ENABLED=false,
 * store là IdempotencyStore.NOOP nên filter bỏ qua hoàn toàn.
 *
 * <p>Bốn trường hợp: khóa mới -> xử lý và lưu COMPLETED cùng transaction với đơn hàng; trùng khóa,
 * trùng nội dung, đã COMPLETED -> trả lại đúng response cũ; trùng khóa, khác nội dung -> 422;
 * trùng khóa đang PROCESSING -> 409. Response lỗi (không phải 2xx) không được lưu: transaction
 * rollback và khóa được giải phóng để client thử lại cùng khóa.
 */
@Component
public class IdempotencyFilter extends OncePerRequestFilter {
    public static final String HEADER = "Idempotency-Key";
    private static final Set<String> PROTECTED_PATHS = Set.of("/api/orders", "/api/cart/checkout");
    private static final int MAX_KEY_LENGTH = 128;

    private final IdempotencyStore store;
    private final UserRepository users;
    private final TransactionRunner transactions;
    private final Duration ttl;
    private final Duration processingTimeout;
    private final Clock clock;

    @Autowired
    public IdempotencyFilter(IdempotencyStore store, UserRepository users, TransactionRunner transactions,
                             @Value("${app.idempotency.ttl:PT24H}") Duration ttl,
                             @Value("${app.idempotency.processing-timeout:PT2M}") Duration processingTimeout) {
        this(store, users, transactions, ttl, processingTimeout, Clock.systemUTC());
    }

    IdempotencyFilter(IdempotencyStore store, UserRepository users, TransactionRunner transactions,
                      Duration ttl, Duration processingTimeout, Clock clock) {
        this.store = store;
        this.users = users;
        this.transactions = transactions;
        this.ttl = ttl;
        this.processingTimeout = processingTimeout;
        this.clock = clock;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !store.enabled() || !"POST".equalsIgnoreCase(request.getMethod())
                || !PROTECTED_PATHS.contains(request.getRequestURI());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String key = request.getHeader(HEADER);
        if (key == null || key.isBlank()) {
            chain.doFilter(request, response);
            return;
        }
        key = key.trim();
        if (key.length() > MAX_KEY_LENGTH) {
            reject(request, response, 400, "IDEMPOTENCY_KEY_INVALID", "Idempotency-Key tối đa 128 ký tự");
            return;
        }
        try {
            Long userId = currentUserId();
            if (userId == null) {
                chain.doFilter(request, response);
                return;
            }

            CachedBodyRequest cached = new CachedBodyRequest(request);
            String hash = sha256(request.getMethod() + " " + request.getRequestURI() + "\n", cached.body());
            IdempotencyStore.Outcome outcome = store.begin(userId, key, hash, clock.instant().plus(processingTimeout));
            switch (outcome.kind()) {
                case REPLAY -> replay(response, outcome);
                case MISMATCH -> reject(request, response, 422, "IDEMPOTENCY_KEY_REUSED",
                        "Idempotency-Key đã được dùng với nội dung request khác");
                case IN_PROGRESS -> reject(request, response, 409, "IDEMPOTENCY_IN_PROGRESS",
                        "Request với Idempotency-Key này đang được xử lý");
                case NEW -> process(cached, response, chain, userId, key);
            }
        } catch (ServiceUnavailableException unavailable) {
            response.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(unavailable.retryAfterSeconds()));
            reject(request, response, 503, "SERVICE_UNAVAILABLE", unavailable.getMessage());
        }
    }

    private void process(CachedBodyRequest request, HttpServletResponse response, FilterChain chain,
                         Long userId, String key) throws IOException, ServletException {
        ContentCachingResponseWrapper wrapped = new ContentCachingResponseWrapper(response);
        try {
            // Transaction do filter mở: service/controller tham gia vào, nên đơn hàng và bản ghi COMPLETED
            // cùng commit hoặc cùng rollback.
            transactions.execute(() -> {
                try {
                    chain.doFilter(request, wrapped);
                } catch (IOException | ServletException exception) {
                    throw new FilterFailure(exception);
                }
                int status = wrapped.getStatus();
                if (status < 200 || status >= 300) throw new NotStored();
                store.complete(userId, key, status,
                        new String(wrapped.getContentAsByteArray(), StandardCharsets.UTF_8),
                        clock.instant().plus(ttl));
                return null;
            });
        } catch (NotStored notStored) {
            abandonIfAvailable(userId, key);   // lỗi nghiệp vụ/validation: trả nguyên response, không lưu
        } catch (FilterFailure failure) {
            abandonIfAvailable(userId, key);
            if (failure.getCause() instanceof IOException io) throw io;
            throw (ServletException) failure.getCause();
        } catch (RuntimeException exception) {
            abandonIfAvailable(userId, key);
            throw exception;
        }
        wrapped.copyBodyToResponse();
    }

    private void abandonIfAvailable(Long userId, String key) {
        try {
            store.abandon(userId, key);
        } catch (ServiceUnavailableException ignored) {
            // Khi database circuit breaker đang OPEN, khóa sẽ tự hết hạn theo processingTimeout.
        }
    }

    private Long currentUserId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || auth instanceof AnonymousAuthenticationToken) return null;
        return users.findByEmail(auth.getName().toLowerCase(Locale.ROOT)).map(User::id).orElse(null);
    }

    private void replay(HttpServletResponse response, IdempotencyStore.Outcome outcome) throws IOException {
        response.setStatus(outcome.responseStatus());
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        response.setHeader("Idempotent-Replayed", "true");
        byte[] body = outcome.responseBody() == null ? new byte[0] : outcome.responseBody().getBytes(StandardCharsets.UTF_8);
        response.setContentLength(body.length);
        response.getOutputStream().write(body);
    }

    private void reject(HttpServletRequest request, HttpServletResponse response, int status, String code,
                        String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        String json = "{\"timestamp\":\"" + Instant.now() + "\",\"status\":" + status + ",\"code\":\"" + code
                + "\",\"message\":\"" + message + "\",\"path\":\"" + request.getRequestURI() + "\",\"fields\":null}";
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        response.setContentLength(body.length);
        response.getOutputStream().write(body);
    }

    private static String sha256(String prefix, byte[] body) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(prefix.getBytes(StandardCharsets.UTF_8));
            digest.update(body);
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** Tín hiệu nội bộ để rollback khi response không phải 2xx. */
    private static final class NotStored extends RuntimeException {
        NotStored() {
            super(null, null, false, false);
        }
    }

    private static final class FilterFailure extends RuntimeException {
        FilterFailure(Exception cause) {
            super(cause);
        }
    }

    /** Đọc sẵn body để vừa băm được vừa cho controller đọc lại. */
    private static final class CachedBodyRequest extends HttpServletRequestWrapper {
        private final byte[] body;

        CachedBodyRequest(HttpServletRequest request) throws IOException {
            super(request);
            this.body = request.getInputStream().readAllBytes();
        }

        byte[] body() {
            return body;
        }

        @Override
        public ServletInputStream getInputStream() {
            ByteArrayInputStream in = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override public boolean isFinished() { return in.available() == 0; }
                @Override public boolean isReady() { return true; }
                @Override public void setReadListener(ReadListener listener) { throw new UnsupportedOperationException(); }
                @Override public int read() { return in.read(); }
            };
        }

        @Override
        public BufferedReader getReader() {
            String encoding = getCharacterEncoding();
            Charset charset = encoding == null ? StandardCharsets.UTF_8 : Charset.forName(encoding);
            return new BufferedReader(new InputStreamReader(getInputStream(), charset));
        }
    }
}