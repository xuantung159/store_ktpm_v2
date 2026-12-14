package vn.edu.sales.application.port.out;

import vn.edu.sales.domain.model.AuthIdentity;
import vn.edu.sales.domain.model.Role;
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

    /**
     * Changes the account role in one atomic UPDATE. With {@code revokeTokens} the token version is
     * increased so existing JWTs stop working immediately and the user must sign in with the new role.
     */
    default void updateRole(Long id, Role role, boolean revokeTokens) {
        throw new UnsupportedOperationException("updateRole is not supported by this repository");
    }

    /**
     * Increments {@code token_version} in one atomic UPDATE, revoking every JWT issued before this call
     * without locking the account.
     */
    default void revokeAllTokens(Long id) {
        throw new UnsupportedOperationException("revokeAllTokens is not supported by this repository");
    }
}