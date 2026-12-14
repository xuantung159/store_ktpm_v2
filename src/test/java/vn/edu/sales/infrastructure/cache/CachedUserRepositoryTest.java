package vn.edu.sales.infrastructure.cache;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import vn.edu.sales.application.port.out.AuthUserCache;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.domain.model.AuthIdentity;
import vn.edu.sales.domain.model.Role;
import vn.edu.sales.domain.model.User;
import vn.edu.sales.domain.model.UserStatus;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class CachedUserRepositoryTest {
    private final FakeUsers database = new FakeUsers();
    private final MemoryCache cache = new MemoryCache();
    private final CachedUserRepository repository = new CachedUserRepository(database, cache);

    @AfterEach
    void clearState() {
        SecurityContextHolder.clearContext();
        if (TransactionSynchronizationManager.isSynchronizationActive())
            TransactionSynchronizationManager.clearSynchronization();
    }

    private User alice() {
        return database.save(new User(1L, "alice@example.test", "bcrypt-hash", "Alice", Role.CUSTOMER,
                UserStatus.ACTIVE, null, 2));
    }

    @Test
    void missReadsTheDatabaseOnceThenTheCacheAnswers() {
        alice();

        assertThat(repository.findIdentityByEmail("ALICE@example.test")).isPresent();
        assertThat(repository.findIdentityByEmail("alice@example.test").orElseThrow().tokenVersion()).isEqualTo(2);

        assertThat(database.identityLoads).isEqualTo(1);
        assertThat(cache.puts).isEqualTo(1);
    }

    @Test
    void unknownAccountsAreNotCached() {
        repository.findIdentityByEmail("ghost@example.test");
        repository.findIdentityByEmail("ghost@example.test");

        assertThat(database.identityLoads).isEqualTo(2);
        assertThat(cache.puts).isZero();
    }

    @Test
    void lookupsThatNeedCredentialsAlwaysGoToTheDatabase() {
        alice();

        repository.findByEmail("alice@example.test");
        repository.findByEmail("alice@example.test");

        assertThat(database.fullLoads).isEqualTo(2);
        assertThat(cache.gets).isZero();
    }

    @Test
    void identityVerifiedForThisRequestIsReusedWithoutTheCacheOrTheDatabase() {
        User alice = alice();
        AuthIdentity verified = AuthIdentity.from(alice);
        var authentication = new UsernamePasswordAuthenticationToken("alice@example.test", null, List.of());
        authentication.setDetails(verified);
        SecurityContextHolder.getContext().setAuthentication(authentication);

        assertThat(repository.findIdentityByEmail("alice@example.test")).containsSame(verified);

        assertThat(cache.gets).isZero();
        assertThat(database.identityLoads).isZero();
    }

    @Test
    void identityVerifiedForThisRequestIsNotUsedForAnotherAccount() {
        User alice = alice();
        database.save(new User(9L, "admin@example.test", "bcrypt-hash", "Admin", Role.ADMIN, UserStatus.ACTIVE, null));
        var authentication = new UsernamePasswordAuthenticationToken("alice@example.test", null, List.of());
        authentication.setDetails(AuthIdentity.from(alice));
        SecurityContextHolder.getContext().setAuthentication(authentication);

        assertThat(repository.findIdentityByEmail("admin@example.test").orElseThrow().role()).isEqualTo(Role.ADMIN);
        assertThat(database.identityLoads).isEqualTo(1);
    }

    @Test
    void cachedEntryForAnotherAccountIsIgnored() {
        alice();
        cache.entries.put("alice@example.test", new AuthIdentity(5L, "mallory@example.test", Role.ADMIN,
                UserStatus.ACTIVE, 0));

        AuthIdentity found = repository.findIdentityByEmail("alice@example.test").orElseThrow();

        assertThat(found.role()).isEqualTo(Role.CUSTOMER);
        assertThat(database.identityLoads).isEqualTo(1);
    }

    @Test
    void statusChangeEvictsTheEntryAndTheNextReadSeesTheLock() {
        User alice = alice();
        repository.findIdentityByEmail("alice@example.test");

        repository.updateStatus(alice.id(), UserStatus.LOCKED, true);

        assertThat(cache.entries).doesNotContainKey("alice@example.test");
        AuthIdentity next = repository.findIdentityByEmail("alice@example.test").orElseThrow();
        assertThat(next.status()).isEqualTo(UserStatus.LOCKED);
        assertThat(next.tokenVersion()).isEqualTo(3);
    }

    @Test
    void passwordChangeAndSaveEvictTheEntry() {
        User alice = alice();
        repository.findIdentityByEmail("alice@example.test");
        repository.updatePassword(alice.id(), "new-hash");
        assertThat(cache.entries).doesNotContainKey("alice@example.test");

        repository.findIdentityByEmail("alice@example.test");
        repository.save(alice);
        assertThat(cache.entries).doesNotContainKey("alice@example.test");
    }

    @Test
    void roleChangeAndRevokeAllTokensEvictTheEntry() {
        User alice = alice();
        repository.findIdentityByEmail("alice@example.test");

        repository.updateRole(alice.id(), Role.STAFF, true);
        assertThat(cache.entries).doesNotContainKey("alice@example.test");
        AuthIdentity promoted = repository.findIdentityByEmail("alice@example.test").orElseThrow();
        assertThat(promoted.role()).isEqualTo(Role.STAFF);
        assertThat(promoted.tokenVersion()).isEqualTo(3);

        repository.revokeAllTokens(alice.id());
        assertThat(cache.entries).doesNotContainKey("alice@example.test");
        AuthIdentity revoked = repository.findIdentityByEmail("alice@example.test").orElseThrow();
        assertThat(revoked.tokenVersion()).isEqualTo(4);
    }

    @Test
    void evictionInsideATransactionRunsAgainAfterCommit() {
        User alice = alice();
        TransactionSynchronizationManager.initSynchronization();

        repository.save(alice);
        assertThat(cache.evictions).isEqualTo(1);

        // Another request loads the pre-commit version while the transaction is still open.
        cache.put(AuthIdentity.from(alice));
        for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) sync.afterCommit();

        assertThat(cache.evictions).isEqualTo(2);
        assertThat(cache.entries).doesNotContainKey("alice@example.test");
    }

    private static final class MemoryCache implements AuthUserCache {
        final Map<String, AuthIdentity> entries = new HashMap<>();
        int gets, puts, evictions;

        @Override public Optional<AuthIdentity> get(String email) {
            gets++;
            return Optional.ofNullable(entries.get(email));
        }

        @Override public void put(AuthIdentity identity) {
            puts++;
            entries.put(identity.email().toLowerCase(), identity);
        }

        @Override public void evict(String email) {
            evictions++;
            entries.remove(email);
        }
    }

    private static final class FakeUsers implements UserRepository {
        final Map<String, User> byEmail = new HashMap<>();
        int identityLoads, fullLoads;

        @Override public User save(User user) {
            byEmail.put(user.email(), user);
            return user;
        }

        @Override public Optional<User> findById(Long id) {
            return byEmail.values().stream().filter(user -> user.id().equals(id)).findFirst();
        }

        @Override public Optional<User> findByEmail(String email) {
            fullLoads++;
            return Optional.ofNullable(byEmail.get(email));
        }

        @Override public Optional<AuthIdentity> findIdentityByEmail(String email) {
            identityLoads++;
            return Optional.ofNullable(byEmail.get(email)).map(AuthIdentity::from);
        }

        @Override public boolean existsByEmail(String email) { return byEmail.containsKey(email); }

        @Override public long count() { return byEmail.size(); }

        @Override public void updatePassword(Long id, String passwordHash) { }

        @Override public void updateStatus(Long id, UserStatus status, boolean revokeTokens) {
            User user = findById(id).orElseThrow();
            byEmail.put(user.email(), new User(user.id(), user.email(), user.passwordHash(), user.fullName(),
                    user.role(), status, null, user.tokenVersion() + (revokeTokens ? 1 : 0)));
        }

        @Override public void updateRole(Long id, Role role, boolean revokeTokens) {
            User user = findById(id).orElseThrow();
            byEmail.put(user.email(), new User(user.id(), user.email(), user.passwordHash(), user.fullName(),
                    role, user.status(), null, user.tokenVersion() + (revokeTokens ? 1 : 0)));
        }

        @Override public void revokeAllTokens(Long id) {
            User user = findById(id).orElseThrow();
            byEmail.put(user.email(), new User(user.id(), user.email(), user.passwordHash(), user.fullName(),
                    user.role(), user.status(), null, user.tokenVersion() + 1));
        }
    }
}