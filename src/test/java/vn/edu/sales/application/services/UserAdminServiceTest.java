package vn.edu.sales.application.services;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vn.edu.sales.application.port.out.TransactionRunner;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.domain.exception.BusinessConflictException;
import vn.edu.sales.domain.exception.ResourceNotFoundException;
import vn.edu.sales.domain.model.AuthIdentity;
import vn.edu.sales.domain.model.Role;
import vn.edu.sales.domain.model.User;
import vn.edu.sales.domain.model.UserStatus;

import java.util.Optional;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class UserAdminServiceTest {
    private final UserRepository users = mock(UserRepository.class);
    private UserAdminService service;

    @BeforeEach
    void setUp() {
        TransactionRunner direct = new TransactionRunner() {
            @Override public <T> T execute(Supplier<T> work) { return work.get(); }
        };
        service = new UserAdminService(users, direct);
        when(users.findIdentityByEmail("admin@example.test"))
                .thenReturn(Optional.of(new AuthIdentity(1L, "admin@example.test", Role.ADMIN, UserStatus.ACTIVE, 0)));
        when(users.findIdentityByEmail("customer@example.test"))
                .thenReturn(Optional.of(new AuthIdentity(2L, "customer@example.test", Role.CUSTOMER, UserStatus.ACTIVE, 0)));
    }

    private User customer(UserStatus status, int tokenVersion) {
        return new User(2L, "customer@example.test", "hash", "Customer", Role.CUSTOMER, status, null, tokenVersion);
    }

    @Test
    void lockingRevokesTokensAndReturnsTheUpdatedAccount() {
        when(users.findById(2L)).thenReturn(Optional.of(customer(UserStatus.ACTIVE, 4)),
                Optional.of(customer(UserStatus.LOCKED, 5)));

        User result = service.changeStatus("ADMIN@example.test", 2L, UserStatus.LOCKED);

        assertThat(result.status()).isEqualTo(UserStatus.LOCKED);
        verify(users).updateStatus(2L, UserStatus.LOCKED, true);
    }

    @Test
    void unlockingDoesNotRevokeAnything() {
        when(users.findById(2L)).thenReturn(Optional.of(customer(UserStatus.LOCKED, 5)),
                Optional.of(customer(UserStatus.ACTIVE, 5)));

        service.changeStatus("admin@example.test", 2L, UserStatus.ACTIVE);

        verify(users).updateStatus(2L, UserStatus.ACTIVE, false);
    }

    @Test
    void sameStatusIsANoOp() {
        when(users.findById(2L)).thenReturn(Optional.of(customer(UserStatus.ACTIVE, 0)));

        User result = service.changeStatus("admin@example.test", 2L, UserStatus.ACTIVE);

        assertThat(result.status()).isEqualTo(UserStatus.ACTIVE);
        verify(users, never()).updateStatus(anyLong(), any(), anyBoolean());
    }

    @Test
    void anAdministratorCannotChangeTheirOwnStatus() {
        when(users.findById(1L)).thenReturn(Optional.of(
                new User(1L, "admin@example.test", "hash", "Admin", Role.ADMIN, UserStatus.ACTIVE, null)));

        assertThatThrownBy(() -> service.changeStatus("admin@example.test", 1L, UserStatus.LOCKED))
                .isInstanceOf(BusinessConflictException.class);
        verify(users, never()).updateStatus(anyLong(), any(), anyBoolean());
    }

    @Test
    void onlyAnActiveAdministratorMayChangeStatus() {
        assertThatThrownBy(() -> service.changeStatus("customer@example.test", 1L, UserStatus.LOCKED))
                .isInstanceOf(ResourceNotFoundException.class);
        assertThatThrownBy(() -> service.changeStatus("nobody@example.test", 2L, UserStatus.LOCKED))
                .isInstanceOf(ResourceNotFoundException.class);
        verify(users, never()).updateStatus(anyLong(), any(), anyBoolean());
    }

    @Test
    void unknownTargetAndMissingStatusAreRejected() {
        when(users.findById(99L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.changeStatus("admin@example.test", 99L, UserStatus.LOCKED))
                .isInstanceOf(ResourceNotFoundException.class);
        assertThatThrownBy(() -> service.changeStatus("admin@example.test", 2L, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void changeRoleUpdatesRoleAndRevokesTokens() {
        User staff = new User(2L, "customer@example.test", "hash", "Customer", Role.STAFF, UserStatus.ACTIVE, null, 1);
        when(users.findById(2L)).thenReturn(Optional.of(customer(UserStatus.ACTIVE, 0)), Optional.of(staff));

        User updated = service.changeRole("admin@example.test", 2L, Role.STAFF);

        assertThat(updated.role()).isEqualTo(Role.STAFF);
        verify(users).updateRole(2L, Role.STAFF, true);
    }

    @Test
    void changeRoleNoOpWhenSameRoleAndRejectsSelfChangeOrStaffActor() {
        when(users.findById(2L)).thenReturn(Optional.of(customer(UserStatus.ACTIVE, 0)));
        assertThat(service.changeRole("admin@example.test", 2L, Role.CUSTOMER).role()).isEqualTo(Role.CUSTOMER);
        verify(users, never()).updateRole(anyLong(), any(), anyBoolean());

        when(users.findById(1L)).thenReturn(Optional.of(
                new User(1L, "admin@example.test", "hash", "Admin", Role.ADMIN, UserStatus.ACTIVE, null)));
        assertThatThrownBy(() -> service.changeRole("admin@example.test", 1L, Role.STAFF))
                .isInstanceOf(BusinessConflictException.class);

        when(users.findIdentityByEmail("staff@example.test"))
                .thenReturn(Optional.of(new AuthIdentity(3L, "staff@example.test", Role.STAFF, UserStatus.ACTIVE, 0)));
        assertThatThrownBy(() -> service.changeRole("staff@example.test", 2L, Role.STAFF))
                .isInstanceOf(ResourceNotFoundException.class);
        assertThatThrownBy(() -> service.changeRole("admin@example.test", 2L, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void revokeUserTokensRequiresAdminPermissionAndExistingTarget() {
        when(users.findById(2L)).thenReturn(Optional.of(customer(UserStatus.ACTIVE, 0)));

        service.revokeUserTokens("admin@example.test", 2L);
        verify(users).revokeAllTokens(2L);

        when(users.findById(99L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.revokeUserTokens("admin@example.test", 99L))
                .isInstanceOf(ResourceNotFoundException.class);
        assertThatThrownBy(() -> service.revokeUserTokens("customer@example.test", 2L))
                .isInstanceOf(ResourceNotFoundException.class);
    }
}