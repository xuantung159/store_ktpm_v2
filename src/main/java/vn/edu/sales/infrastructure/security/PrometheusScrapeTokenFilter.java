package vn.edu.sales.infrastructure.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;

/**
 * Xác thực Bearer token tĩnh cho Prometheus khi scrape /actuator/prometheus.
 * So sánh hằng thời gian trong bộ nhớ và không truy vấn DB để Prometheus vẫn thu thập được
 * metrics ngay cả khi Database Circuit Breaker đang OPEN.
 */
public class PrometheusScrapeTokenFilter extends OncePerRequestFilter {
    private static final String PROMETHEUS_PATH = "/actuator/prometheus";
    private final byte[] expectedTokenBytes;

    public PrometheusScrapeTokenFilter(String scrapeToken) {
        String normalized = scrapeToken == null ? "" : scrapeToken.trim();
        this.expectedTokenBytes = normalized.isEmpty() ? null : normalized.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        if (expectedTokenBytes != null && PROMETHEUS_PATH.equals(request.getRequestURI())) {
            String authorization = request.getHeader(HttpHeaders.AUTHORIZATION);
            if (authorization != null && authorization.startsWith("Bearer ")) {
                byte[] provided = authorization.substring(7).trim().getBytes(StandardCharsets.UTF_8);
                if (MessageDigest.isEqual(expectedTokenBytes, provided)) {
                    var auth = new UsernamePasswordAuthenticationToken(
                            "prometheus-scraper",
                            null,
                            List.of(new SimpleGrantedAuthority("ROLE_PROMETHEUS"))
                    );
                    SecurityContextHolder.getContext().setAuthentication(auth);
                }
            }
        }
        filterChain.doFilter(request, response);
    }
}
