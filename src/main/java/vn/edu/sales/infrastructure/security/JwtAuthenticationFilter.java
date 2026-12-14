package vn.edu.sales.infrastructure.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import vn.edu.sales.application.port.out.TokenBlacklistStore;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.domain.exception.ServiceUnavailableException;
import vn.edu.sales.domain.model.AuthIdentity;
import vn.edu.sales.domain.model.Permission;
import vn.edu.sales.domain.model.UserStatus;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Verifies the JWT, checks the token blacklist ({@code jti}) and validates against the account on every request,
 * so a logged-out token, locked account, changed role, revoked session or fresh password change stops old tokens
 * immediately instead of waiting for expiration.
 * Also populates both the {@code ROLE_*} authority and fine-grained RBAC {@link Permission} authorities.
 */
@Component
public class JwtAuthenticationFilter extends OncePerRequestFilter {
    private final JwtTokenProvider jwtTokenProvider;
    private final UserRepository users;
    private final TokenBlacklistStore tokenBlacklist;
    private final ObjectMapper objectMapper;

    public JwtAuthenticationFilter(JwtTokenProvider jwtTokenProvider, UserRepository users) {
        this(jwtTokenProvider, users, TokenBlacklistStore.NOOP, new ObjectMapper());
    }

    public JwtAuthenticationFilter(JwtTokenProvider jwtTokenProvider, UserRepository users, ObjectMapper objectMapper) {
        this(jwtTokenProvider, users, TokenBlacklistStore.NOOP, objectMapper);
    }

    @Autowired
    public JwtAuthenticationFilter(JwtTokenProvider jwtTokenProvider, UserRepository users,
                                   TokenBlacklistStore tokenBlacklist, ObjectMapper objectMapper) {
        this.jwtTokenProvider = jwtTokenProvider;
        this.users = users;
        this.tokenBlacklist = tokenBlacklist == null ? TokenBlacklistStore.NOOP : tokenBlacklist;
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
                            authoritiesFor(identity.get())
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
        if (tokenBlacklist.isBlacklisted(claims.tokenId())) {
            return Optional.empty();
        }
        return users.findIdentityByEmail(claims.email().toLowerCase(Locale.ROOT))
                .filter(user -> user.status() == UserStatus.ACTIVE)
                .filter(user -> user.tokenVersion() == claims.tokenVersion());
    }

    private static List<GrantedAuthority> authoritiesFor(AuthIdentity identity) {
        List<GrantedAuthority> authorities = new ArrayList<>();
        authorities.add(new SimpleGrantedAuthority("ROLE_" + identity.role().name()));
        for (Permission permission : identity.permissions()) {
            authorities.add(new SimpleGrantedAuthority(permission.name()));
        }
        return authorities;
    }
}