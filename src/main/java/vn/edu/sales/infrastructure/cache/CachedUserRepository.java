package vn.edu.sales.infrastructure.cache;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import vn.edu.sales.application.port.out.AuthUserCache;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.domain.model.AuthIdentity;
import vn.edu.sales.domain.model.Role;
import vn.edu.sales.domain.model.User;
import vn.edu.sales.domain.model.UserStatus;

import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * Decorator that answers {@link #findIdentityByEmail} without touching the database when it can.
 * Order of lookups: the identity already verified for this request, then the cache, then the database.
 * Everything else, including every method that returns the password hash, goes straight to the delegate.
 *
 * <p>Every write that can change an identity evicts its cache entry at once and again after the
 * surrounding transaction commits. The second eviction removes an old copy that another request may
 * have loaded from the database while the writing transaction was still open.
 */
public class CachedUserRepository implements UserRepository {
    private final UserRepository delegate;
    private final AuthUserCache cache;

    public CachedUserRepository(UserRepository delegate, AuthUserCache cache) {
        this.delegate = Objects.requireNonNull(delegate);
        this.cache = Objects.requireNonNull(cache);
    }

    @Override
    public Optional<AuthIdentity> findIdentityByEmail(String email) {
        String key = normalize(email);
        Optional<AuthIdentity> verified = verifiedInThisRequest(key);
        if (verified.isPresent()) return verified;
        Optional<AuthIdentity> cached = cache.get(key).filter(identity -> matches(identity, key));
        if (cached.isPresent()) return cached;
        Optional<AuthIdentity> loaded = delegate.findIdentityByEmail(key);
        // Unknown accounts are not cached, so a missing user is looked up again each time.
        loaded.ifPresent(cache::put);
        return loaded;
    }

    @Override
    public User save(User user) {
        User saved = delegate.save(user);
        evictAfterWrite(saved.email());
        return saved;
    }

    @Override
    public void updatePassword(Long id, String passwordHash) {
        Optional<String> email = delegate.findById(id).map(User::email);
        delegate.updatePassword(id, passwordHash);
        email.ifPresent(this::evictAfterWrite);
    }

    @Override
    public void updateStatus(Long id, UserStatus status, boolean revokeTokens) {
        Optional<String> email = delegate.findById(id).map(User::email);
        delegate.updateStatus(id, status, revokeTokens);
        email.ifPresent(this::evictAfterWrite);
    }

    @Override
    public void updateRole(Long id, Role role, boolean revokeTokens) {
        Optional<String> email = delegate.findById(id).map(User::email);
        delegate.updateRole(id, role, revokeTokens);
        email.ifPresent(this::evictAfterWrite);
    }

    @Override
    public void revokeAllTokens(Long id) {
        Optional<String> email = delegate.findById(id).map(User::email);
        delegate.revokeAllTokens(id);
        email.ifPresent(this::evictAfterWrite);
    }

    @Override
    public Optional<User> findById(Long id) {
        return delegate.findById(id);
    }

    @Override
    public Optional<User> findByEmail(String email) {
        return delegate.findByEmail(email);
    }

    @Override
    public boolean existsByEmail(String email) {
        return delegate.existsByEmail(email);
    }

    @Override
    public long count() {
        return delegate.count();
    }

    /**
     * JwtAuthenticationFilter stores the identity it just verified in the authentication details. Services
     * called later in the same request can reuse it, so one request reads the user at most once.
     */
    private Optional<AuthIdentity> verifiedInThisRequest(String key) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getDetails() instanceof AuthIdentity identity
                && matches(identity, key)) {
            return Optional.of(identity);
        }
        return Optional.empty();
    }

    private void evictAfterWrite(String email) {
        String key = normalize(email);
        cache.evict(key);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    cache.evict(key);
                }
            });
        }
    }

    private static boolean matches(AuthIdentity identity, String key) {
        return identity.email().toLowerCase(Locale.ROOT).equals(key);
    }

    private static String normalize(String email) {
        return email == null ? "" : email.trim().toLowerCase(Locale.ROOT);
    }
}