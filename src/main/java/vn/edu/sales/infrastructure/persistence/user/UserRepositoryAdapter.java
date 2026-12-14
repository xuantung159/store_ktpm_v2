package vn.edu.sales.infrastructure.persistence.user;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.domain.model.Role;
import vn.edu.sales.domain.model.User;
import vn.edu.sales.infrastructure.persistence.DatabaseCircuitBreakerGuard;

import java.util.Optional;
import vn.edu.sales.domain.model.UserStatus;

@Repository
public class UserRepositoryAdapter implements UserRepository {
    private final SpringDataUserRepository repository;
    private final DatabaseCircuitBreakerGuard dbGuard;

    public UserRepositoryAdapter(SpringDataUserRepository repository) {
        this(repository, DatabaseCircuitBreakerGuard.noop());
    }

    @Autowired
    public UserRepositoryAdapter(SpringDataUserRepository repository, DatabaseCircuitBreakerGuard dbGuard) {
        this.repository = repository;
        this.dbGuard = dbGuard == null ? DatabaseCircuitBreakerGuard.noop() : dbGuard;
    }

    @Override
    public User save(User user) {
        return dbGuard.execute(() -> toDomain(repository.save(new UserJpaEntity(
                user.id(), user.email(), user.passwordHash(), user.fullName(), user.role(), user.status(), user.tokenVersion()
        ))));
    }

    @Override
    public Optional<User> findById(Long id) {
        return dbGuard.execute(() -> repository.findById(id).map(this::toDomain));
    }

    @Override
    public Optional<User> findByEmail(String email) {
        return dbGuard.execute(() -> repository.findByEmail(email).map(this::toDomain));
    }

    @Override
    public boolean existsByEmail(String email) {
        return dbGuard.execute(() -> repository.existsByEmail(email));
    }

    @Override
    public long count() {
        return dbGuard.execute(repository::count);
    }

    @Override
    public void updatePassword(Long id, String passwordHash) {
        dbGuard.run(() -> repository.updatePassword(id, passwordHash));
    }

    @Override
    public void updateStatus(Long id, UserStatus status, boolean revokeTokens) {
        dbGuard.run(() -> repository.updateStatus(id, status, revokeTokens ? 1 : 0));
    }

    @Override
    public void updateRole(Long id, Role role, boolean revokeTokens) {
        dbGuard.run(() -> repository.updateRole(id, role, revokeTokens ? 1 : 0));
    }

    @Override
    public void revokeAllTokens(Long id) {
        dbGuard.run(() -> repository.incrementTokenVersion(id));
    }

    private User toDomain(UserJpaEntity entity) {
        return new User(entity.getId(), entity.getEmail(), entity.getPasswordHash(), entity.getFullName(),
                entity.getRole(), entity.getStatus(), entity.getCreatedAt(),
                entity.getTokenVersion());
    }
}
