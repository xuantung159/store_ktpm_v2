package vn.edu.sales.infrastructure.persistence.user;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import vn.edu.sales.domain.model.Role;
import vn.edu.sales.domain.model.UserStatus;

import java.util.Optional;

public interface SpringDataUserRepository extends JpaRepository<UserJpaEntity,Long> {
    Optional<UserJpaEntity> findByEmail(String email);

    boolean existsByEmail(String email);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update UserJpaEntity u set u.passwordHash = :hash, u.tokenVersion = u.tokenVersion + 1, "
            + "u.updatedAt = CURRENT_TIMESTAMP where u.id = :id")
    int updatePassword(@Param("id") Long id, @Param("hash") String hash);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update UserJpaEntity u set u.status = :status, u.tokenVersion = u.tokenVersion + :bump, "
            + "u.updatedAt = CURRENT_TIMESTAMP where u.id = :id")
    int updateStatus(@Param("id") Long id, @Param("status") UserStatus status, @Param("bump") int bump);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update UserJpaEntity u set u.role = :role, u.tokenVersion = u.tokenVersion + :bump, "
            + "u.updatedAt = CURRENT_TIMESTAMP where u.id = :id")
    int updateRole(@Param("id") Long id, @Param("role") Role role, @Param("bump") int bump);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update UserJpaEntity u set u.tokenVersion = u.tokenVersion + 1, "
            + "u.updatedAt = CURRENT_TIMESTAMP where u.id = :id")
    int incrementTokenVersion(@Param("id") Long id);
}
