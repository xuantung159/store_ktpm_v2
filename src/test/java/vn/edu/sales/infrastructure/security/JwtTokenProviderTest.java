package vn.edu.sales.infrastructure.security;

import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.Test;
import vn.edu.sales.domain.model.Role;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JwtTokenProviderTest {
    private static final String SECRET = Base64.getEncoder()
            .encodeToString("unit-test-secret-0123456789-abcdefghij".getBytes(StandardCharsets.UTF_8));

    @Test
    void roundTripsUniqueTokenIdSubjectTokenVersionAndExpiration() {
        JwtTokenProvider provider = new JwtTokenProvider(SECRET, 60_000);
        String first = provider.generate("user@example.test", Role.CUSTOMER, 3);
        String second = provider.generate("user@example.test", Role.CUSTOMER, 3);

        var firstClaims = provider.parse(first);
        var secondClaims = provider.parse(second);
        assertThat(firstClaims.tokenId()).isNotBlank();
        assertThat(firstClaims.tokenId()).isNotEqualTo(secondClaims.tokenId());
        assertThat(firstClaims.email()).isEqualTo("user@example.test");
        assertThat(firstClaims.tokenVersion()).isEqualTo(3);
        assertThat(firstClaims.expiresAt()).isAfter(Instant.now());

        var parsed = provider.parseToken(first);
        assertThat(parsed).isPresent();
        assertThat(parsed.get().tokenId()).isEqualTo(firstClaims.tokenId());
        assertThat(provider.parseToken("not-a-jwt")).isEmpty();
    }

    @Test
    void rejectsSignedTokenWithoutJti() {
        JwtTokenProvider provider = new JwtTokenProvider(SECRET, 60_000);
        Instant now = Instant.now();
        String withoutJti = Jwts.builder()
                .subject("user@example.test")
                .claim("role", "CUSTOMER")
                .claim("tv", 0)
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plusSeconds(600)))
                .signWith(Keys.hmacShaKeyFor(Base64.getDecoder().decode(SECRET)))
                .compact();

        assertThatThrownBy(() -> provider.parse(withoutJti)).isInstanceOf(JwtException.class);
        assertThat(provider.parseToken(withoutJti)).isEmpty();
    }

    @Test
    void refusesToStartWithMissingInvalidOrShortSecret() {
        String shortSecret = Base64.getEncoder().encodeToString("too-short".getBytes(StandardCharsets.UTF_8));
        for (String secret : new String[]{null, "", "   ", "not base64 !!", shortSecret}) {
            assertThatThrownBy(() -> new JwtTokenProvider(secret, 60_000))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("JWT_SECRET");
        }
    }
}
