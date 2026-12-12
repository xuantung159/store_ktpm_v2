package vn.edu.sales.infrastructure.persistence.user;

import org.springframework.stereotype.Repository;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.domain.model.User;

import java.util.Optional;
import vn.edu.sales.domain.model.UserStatus;

@Repository
public class UserRepositoryAdapter implements UserRepository {
    private final SpringDataUserRepository repository;

    public UserRepositoryAdapter(SpringDataUserRepository repository) {
        this.repository = repository;
    }

    @Override
    public User save(User user) {
        return toDomain(repository.save(new UserJpaEntity(
                user.id(), user.email(), user.passwordHash(), user.fullName(), user.role(), user.status(), user.tokenVersion()
        )));
    }

    @Override
    public Optional<User> findById(Long id) {
        return repository.findById(id).map(this::toDomain);
    }

    @Override
    public Optional<User> findByEmail(String email) {
        return repository.findByEmail(email).map(this::toDomain);
    }

    @Override
    public boolean existsByEmail(String email) {
        return repository.existsByEmail(email);
    }

    @Override
    public long count() {
        return repository.count();
    }

    @Override
    public void updatePassword(Long id, String passwordHash) {
        repository.updatePassword(id, passwordHash);
    }

    @Override
    public void updateStatus(Long id, UserStatus status, boolean revokeTokens) {
        repository.updateStatus(id, status, revokeTokens ? 1 : 0);
    }

    private User toDomain(UserJpaEntity entity) {
        return new User(entity.getId(), entity.getEmail(), entity.getPasswordHash(), entity.getFullName(),
                entity.getRole(), entity.getStatus(), entity.getCreatedAt(),
                entity.getTokenVersion());
    }
}
