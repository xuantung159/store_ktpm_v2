package vn.edu.sales.application.services;

import vn.edu.sales.application.port.out.TransactionRunner;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.domain.exception.BusinessConflictException;
import vn.edu.sales.domain.exception.ResourceNotFoundException;
import vn.edu.sales.domain.model.AuthIdentity;
import vn.edu.sales.domain.model.Permission;
import vn.edu.sales.domain.model.Role;
import vn.edu.sales.domain.model.User;
import vn.edu.sales.domain.model.UserStatus;

import java.util.Locale;

/** Administrator operations on other accounts (status, RBAC role assignment, and token revocation). */
public class UserAdminService {
    private final UserRepository users;
    private final TransactionRunner transactions;

    public UserAdminService(UserRepository users, TransactionRunner transactions) {
        this.users = users;
        this.transactions = transactions;
    }

    /**
     * Locks or unlocks an account. Locking also revokes every token issued so far, so unlocking
     * later does not bring old tokens back to life; the owner has to sign in again.
     */
    public User changeStatus(String actorEmail, Long targetId, UserStatus status) {
        if (status == null) throw new IllegalArgumentException("Trạng thái tài khoản không hợp lệ");
        return transactions.execute(() -> {
            AuthIdentity actor = requireActorWithPermission(actorEmail, Permission.USER_STATUS_WRITE);
            User target = findTarget(targetId);
            if (target.id().equals(actor.id()))
                throw new BusinessConflictException("Không thể đổi trạng thái tài khoản của chính mình");
            if (target.status() == status) return target;
            users.updateStatus(target.id(), status, status == UserStatus.LOCKED);
            return findTarget(targetId);
        });
    }

    /**
     * Assigns a new RBAC role to another account and revokes all previously issued tokens so the
     * target user must sign in again with the updated permissions.
     */
    public User changeRole(String actorEmail, Long targetId, Role role) {
        if (role == null) throw new IllegalArgumentException("Vai trò người dùng không hợp lệ");
        return transactions.execute(() -> {
            AuthIdentity actor = requireActorWithPermission(actorEmail, Permission.USER_ROLE_WRITE);
            User target = findTarget(targetId);
            if (target.id().equals(actor.id()))
                throw new BusinessConflictException("Không thể đổi vai trò tài khoản của chính mình");
            if (target.role() == role) return target;
            users.updateRole(target.id(), role, true);
            return findTarget(targetId);
        });
    }

    /**
     * Revokes every JWT issued so far for the target account without locking it.
     */
    public void revokeUserTokens(String actorEmail, Long targetId) {
        transactions.execute(() -> {
            requireActorWithPermission(actorEmail, Permission.USER_TOKEN_REVOKE);
            User target = findTarget(targetId);
            users.revokeAllTokens(target.id());
            return null;
        });
    }

    private AuthIdentity requireActorWithPermission(String actorEmail, Permission permission) {
        return users.findIdentityByEmail(actorEmail.toLowerCase(Locale.ROOT))
                .filter(actor -> actor.status() == UserStatus.ACTIVE && actor.hasPermission(permission))
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy ADMIN đang hoạt động"));
    }

    private User findTarget(Long targetId) {
        return users.findById(targetId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy người dùng: " + targetId));
    }
}