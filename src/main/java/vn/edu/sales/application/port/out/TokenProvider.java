package vn.edu.sales.application.port.out;

import vn.edu.sales.domain.model.Role;

import java.time.Instant;
import java.util.Optional;

public interface TokenProvider {
    String generate(String email, Role role, int tokenVersion);

    default String generate(String email, Role role) {
        return generate(email, role, 0);
    }

    default Optional<ParsedToken> parseToken(String token) {
        return Optional.empty();
    }

    record ParsedToken(String tokenId, String email, int tokenVersion, Instant expiresAt) {
    }
}
