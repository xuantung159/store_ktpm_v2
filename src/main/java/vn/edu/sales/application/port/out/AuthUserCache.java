package vn.edu.sales.application.port.out;

import vn.edu.sales.domain.model.AuthIdentity;

import java.util.Optional;

/**
 * Short-lived cache of {@link AuthIdentity} used to authenticate JWT requests without reading
 * the users table every time. Entries are keyed by lower-case e-mail.
 */
public interface AuthUserCache {

    Optional<AuthIdentity> get(String email);

    void put(AuthIdentity identity);

    void evict(String email);

    AuthUserCache NONE = new AuthUserCache() {
        @Override
        public Optional<AuthIdentity> get(String email) {
            return Optional.empty();
        }

        @Override
        public void put(AuthIdentity identity) {
        }

        @Override
        public void evict(String email) {
        }
    };
}