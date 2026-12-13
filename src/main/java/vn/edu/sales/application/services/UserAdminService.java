package vn.edu.sales.application.services;

import vn.edu.sales.application.port.out.TransactionRunner;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.domain.exception.BusinessConflictException;
import vn.edu.sales.domain.exception.ResourceNotFoundException;
import vn.edu.sales.domain.model.AuthIdentity;
import vn.edu.sales.domain.model.Role;
import vn.edu.sales.domain.model.User;
import vn.edu.sales.domain.model.UserStatus;

import java.util.Locale;

/** Administrator operations on other accounts. */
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
            AuthIdentity actor = users.findIdentityByEmail(actorEmail.toLowerCase(Locale.ROOT))
                    .filter(admin -> admin.role() == Role.ADMIN && admin.status() == UserStatus.ACTIVE)
                    .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy ADMIN đang hoạt động"));
            User target = users.findById(targetId)
                    .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy người dùng: " + targetId));
            if (target.id().equals(actor.id()))
                throw new BusinessConflictException("Không thể đổi trạng thái tài khoản của chính mình");
            if (target.status() == status) return target;
            users.updateStatus(target.id(), status, status == UserStatus.LOCKED);
            return users.findById(targetId)
                    .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy người dùng: " + targetId));
        });
    }
}