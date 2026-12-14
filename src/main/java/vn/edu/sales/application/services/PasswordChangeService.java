package vn.edu.sales.application.services;

import vn.edu.sales.application.port.out.PasswordHasher;
import vn.edu.sales.application.port.out.TokenBlacklistStore;
import vn.edu.sales.application.port.out.TokenProvider;
import vn.edu.sales.application.port.out.TransactionRunner;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.domain.exception.InvalidCredentialsException;
import vn.edu.sales.domain.model.UserStatus;

import java.util.Locale;

public class PasswordChangeService {
    private final UserRepository users;
    private final PasswordHasher passwords;
    private final TransactionRunner transactions;
    private final TokenProvider tokenProvider;
    private final TokenBlacklistStore tokenBlacklist;

    public PasswordChangeService(UserRepository users, PasswordHasher passwords, TransactionRunner transactions) {
        this(users, passwords, transactions, null, TokenBlacklistStore.NOOP);
    }

    public PasswordChangeService(UserRepository users, PasswordHasher passwords, TransactionRunner transactions,
                                 TokenProvider tokenProvider, TokenBlacklistStore tokenBlacklist) {
        this.users = users;
        this.passwords = passwords;
        this.transactions = transactions;
        this.tokenProvider = tokenProvider;
        this.tokenBlacklist = tokenBlacklist == null ? TokenBlacklistStore.NOOP : tokenBlacklist;
    }

    public void change(String email, String currentPassword, String newPassword) {
        change(email, currentPassword, newPassword, null);
    }

    public void change(String email, String currentPassword, String newPassword, String currentAccessToken) {
        transactions.execute(() -> {
            var user = users.findByEmail(email.toLowerCase(Locale.ROOT))
                    .filter(account -> account.status() == UserStatus.ACTIVE)
                    .orElseThrow(() -> new InvalidCredentialsException("Tài khoản không còn hoạt động"));
            if (!passwords.matches(currentPassword, user.passwordHash()))
                throw new InvalidCredentialsException("Mật khẩu hiện tại không chính xác");
            PasswordPolicy.requireStrong(newPassword);
            if (passwords.matches(newPassword, user.passwordHash()))
                throw new IllegalArgumentException("Mật khẩu mới phải khác mật khẩu hiện tại");
            users.updatePassword(user.id(), passwords.hash(newPassword));
            return null;
        });
        if (tokenProvider != null && currentAccessToken != null && !currentAccessToken.isBlank()) {
            tokenProvider.parseToken(currentAccessToken.trim())
                    .ifPresent(parsed -> tokenBlacklist.blacklist(parsed.tokenId(), parsed.expiresAt()));
        }
    }
}
