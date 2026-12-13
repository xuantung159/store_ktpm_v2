package vn.edu.sales.infrastructure.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.domain.exception.ServiceUnavailableException;
import vn.edu.sales.domain.model.AuthIdentity;
import vn.edu.sales.domain.model.UserStatus;

import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Verifies the JWT and checks it against the account on every request, so a locked account, a changed role
 * or a fresh password change stops old tokens working at once instead of when they expire.
 * The account lookup goes through {@link UserRepository#findIdentityByEmail}, which a cache may answer
 * (AUTH_USER_CACHE_ENABLED); evictions on password change and on lock keep that cache consistent.
 */
@Component
public class JwtAuthenticationFilter extends OncePerRequestFilter {
    private final JwtTokenProvider jwtTokenProvider;
    private final UserRepository users;
    private final ObjectMapper objectMapper;

    public JwtAuthenticationFilter(JwtTokenProvider jwtTokenProvider, UserRepository users) {
        this(jwtTokenProvider, users, new ObjectMapper());
    }

    @Autowired
    public JwtAuthenticationFilter(JwtTokenProvider jwtTokenProvider, UserRepository users, ObjectMapper objectMapper) {
        this.jwtTokenProvider = jwtTokenProvider;
        this.users = users;
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        String authorization = request.getHeader("Authorization");

        if (SecurityContextHolder.getContext().getAuthentication() == null
                && authorization != null && authorization.startsWith("Bearer ")) {
            try {
                Optional<AuthIdentity> identity = authenticate(authorization.substring(7));
                if (identity.isPresent()) {
                    var authentication = new UsernamePasswordAuthenticationToken(
                            identity.get().email(),
                            null,
                            List.of(new SimpleGrantedAuthority("ROLE_" + identity.get().role().name()))
                    );
                    authentication.setDetails(identity.get());
                    SecurityContextHolder.getContext().setAuthentication(authentication);
                } else {
                    SecurityContextHolder.clearContext();
                }
            } catch (ServiceUnavailableException unavailable) {
                SecurityContextHolder.clearContext();
                response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
                response.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(unavailable.retryAfterSeconds()));
                response.setContentType("application/json;charset=UTF-8");
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("timestamp", Instant.now().toString());
                body.put("status", HttpServletResponse.SC_SERVICE_UNAVAILABLE);
                body.put("code", "SERVICE_UNAVAILABLE");
                body.put("message", unavailable.getMessage());
                body.put("path", request.getRequestURI());
                objectMapper.writeValue(response.getWriter(), body);
                return;
            }
        }

        filterChain.doFilter(request, response);
    }

    private Optional<AuthIdentity> authenticate(String token) {
        JwtTokenProvider.TokenClaims claims;
        try {
            claims = jwtTokenProvider.parse(token);
        } catch (RuntimeException invalidToken) {
            return Optional.empty();
        }
        return users.findIdentityByEmail(claims.email().toLowerCase(Locale.ROOT))
                .filter(user -> user.status() == UserStatus.ACTIVE)
                .filter(user -> user.tokenVersion() == claims.tokenVersion());
    }
}