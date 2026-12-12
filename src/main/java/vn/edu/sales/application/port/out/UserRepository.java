package vn.edu.sales.application.port.out;

import vn.edu.sales.domain.model.AuthIdentity;
import vn.edu.sales.domain.model.User;
import vn.edu.sales.domain.model.UserStatus;

import java.util.Optional;

public interface UserRepository {
    User save(User user);

    Optional<User> findById(Long id);

    Optional<User> findByEmail(String email);

    boolean existsByEmail(String email);

    long count();

    void updatePassword(Long id, String passwordHash);

    /**
     * Identity of an account without credentials. Callers that only need the id, role, status or token
     * version use this instead of {@link #findByEmail}, which lets a caching decorator answer it.
     */
    default Optional<AuthIdentity> findIdentityByEmail(String email) {
        return findByEmail(email).map(AuthIdentity::from);
    }

    /**
     * Changes the account status in one atomic UPDATE (it never rewrites other columns, so a concurrent
     * password change cannot be lost). With {@code revokeTokens} the token version is increased, which
     * invalidates every JWT issued before this call.
     */
    default void updateStatus(Long id, UserStatus status, boolean revokeTokens) {
        throw new UnsupportedOperationException("updateStatus is not supported by this repository");
    }
}