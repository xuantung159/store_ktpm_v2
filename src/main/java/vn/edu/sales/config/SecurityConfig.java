package vn.edu.sales.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import vn.edu.sales.api.system.common.ApiError;
import vn.edu.sales.infrastructure.security.JwtAuthenticationFilter;
import vn.edu.sales.infrastructure.ratelimit.RateLimitFilter;
import vn.edu.sales.infrastructure.security.PrometheusScrapeTokenFilter;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

@Configuration
@EnableMethodSecurity
public class SecurityConfig {
    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    CorsConfigurationSource corsConfigurationSource(
            @Value("${app.cors.allowed-origins:}") List<String> allowedOrigins) {
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        List<String> origins = allowedOrigins.stream().map(String::trim).filter(origin -> !origin.isEmpty()).toList();
        if (origins.contains("*"))
            throw new IllegalStateException("app.cors.allowed-origins không được dùng '*'; hãy liệt kê origin cụ thể");
        if (origins.isEmpty()) return source;
        CorsConfiguration api = new CorsConfiguration();
        api.setAllowedOrigins(origins);
        api.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        api.setAllowedHeaders(List.of("Authorization", "Content-Type"));
        api.setExposedHeaders(List.of("Retry-After"));
        api.setAllowCredentials(false);
        api.setMaxAge(Duration.ofHours(1));
        source.registerCorsConfiguration("/api/**", api);
        return source;
    }

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, JwtAuthenticationFilter jwtFilter,
                                            RateLimitFilter rateLimitFilter,
                                            ObjectMapper objectMapper,
                                            MonitoringProperties monitoringProperties,
                                            @Value("${spring.h2.console.enabled:false}") boolean h2ConsoleEnabled)
            throws Exception {
        String scrapeToken = monitoringProperties.getPrometheus().getScrapeToken();
        boolean hasScrapeToken = scrapeToken != null && !scrapeToken.isBlank();
        boolean prometheusPublic = !hasScrapeToken && monitoringProperties.getPrometheus().isPublicEnabled();

        List<String> publicPaths = new ArrayList<>(List.of(
                "/api/auth/register", "/api/auth/login",
                "/swagger-ui/**", "/swagger-ui.html",
                "/v3/api-docs/**", "/error", "/api/health", "/actuator/health"));
        if (prometheusPublic) {
            publicPaths.add("/actuator/prometheus");
        }
        // H2 console chỉ mở khi đang bật (profile H2 local); profile mysql tắt nên đường dẫn này bị chặn.
        if (h2ConsoleEnabled) publicPaths.add("/h2-console/**");
        return http
                .csrf(csrf -> csrf.disable())
                .cors(Customizer.withDefaults())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .headers(headers -> headers.frameOptions(frame -> frame.sameOrigin()))
                .exceptionHandling(exceptions -> exceptions
                        .authenticationEntryPoint((request, response, exception) -> {
                            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                            response.setContentType("application/json;charset=UTF-8");
                            objectMapper.writeValue(response.getWriter(), ApiError.of(
                                    HttpServletResponse.SC_UNAUTHORIZED, "UNAUTHORIZED",
                                    "Yêu cầu đăng nhập", request.getRequestURI()));
                        })
                        .accessDeniedHandler((request, response, exception) -> {
                            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
                            response.setContentType("application/json;charset=UTF-8");
                            objectMapper.writeValue(response.getWriter(), ApiError.of(
                                    HttpServletResponse.SC_FORBIDDEN, "FORBIDDEN",
                                    "Không đủ quyền truy cập", request.getRequestURI()));
                        }))
                .authorizeHttpRequests(auth -> {
                    auth.requestMatchers(publicPaths.toArray(String[]::new)).permitAll();
                    if (!prometheusPublic) {
                        auth.requestMatchers("/actuator/prometheus").hasAnyRole("PROMETHEUS", "ADMIN");
                    }
                    auth.requestMatchers(HttpMethod.POST, "/api/auth/logout", "/api/auth/revoke-all")
                                    .hasAuthority("TOKEN_REVOKE_SELF")
                            .requestMatchers(HttpMethod.GET, "/api/products/**").permitAll()
                            .requestMatchers("/api/cart/**", "/api/cart").hasAuthority("CART_MANAGE")
                            .requestMatchers("/api/orders/**")
                                    .hasAnyAuthority("ORDER_CREATE", "ORDER_READ_OWN", "ORDER_CANCEL_OWN", "ORDER_PAY_OWN")
                            .requestMatchers("/api/products/**").hasAuthority("PRODUCT_WRITE")
                            .requestMatchers("/api/admin/orders/**")
                                    .hasAnyAuthority("ORDER_READ_ALL", "ORDER_UPDATE_STATUS")
                            .requestMatchers("/api/admin/products/*/inventory", "/api/admin/products/*/inventory/**")
                                    .hasAnyAuthority("INVENTORY_READ", "INVENTORY_ADJUST")
                            .requestMatchers("/api/admin/users/**")
                                    .hasAnyAuthority("USER_STATUS_WRITE", "USER_ROLE_WRITE", "USER_TOKEN_REVOKE")
                            .requestMatchers("/api/admin/**").hasRole("ADMIN")
                            .requestMatchers("/actuator/**").hasAuthority("SYSTEM_MONITOR")
                            .anyRequest().authenticated();
                })
                .addFilterBefore(jwtFilter, UsernamePasswordAuthenticationFilter.class)
                .addFilterBefore(rateLimitFilter, JwtAuthenticationFilter.class)
                .addFilterBefore(new PrometheusScrapeTokenFilter(scrapeToken), JwtAuthenticationFilter.class)
                .build();
    }
}
