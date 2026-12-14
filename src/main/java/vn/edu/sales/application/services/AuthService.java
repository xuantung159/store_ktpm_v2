package vn.edu.sales.application.services;

import vn.edu.sales.application.port.out.PasswordHasher;
import vn.edu.sales.application.port.out.StoreMetricsRecorder;
import vn.edu.sales.application.port.out.TokenBlacklistStore;
import vn.edu.sales.application.port.out.TokenProvider;
import vn.edu.sales.application.port.out.TransactionRunner;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.domain.exception.BusinessConflictException;
import vn.edu.sales.domain.exception.InvalidCredentialsException;
import vn.edu.sales.domain.exception.TooManyAttemptsException;
import vn.edu.sales.domain.model.Role;
import vn.edu.sales.domain.model.User;
import vn.edu.sales.domain.model.UserStatus;

import java.time.Clock;
import java.time.Duration;
import java.util.Locale;
import java.util.function.Supplier;

public class AuthService {
    private static final TransactionRunner DIRECT_TRANSACTION = new TransactionRunner() {
        @Override
        public <T> T execute(Supplier<T> work) {
            return work.get();
        }
    };

    private final UserRepository userRepository;
    private final PasswordHasher passwordHasher;
    private final TokenProvider tokenProvider;
    private final LoginAttemptLimiter loginAttempts;
    private final StoreMetricsRecorder metrics;
    private final TokenBlacklistStore tokenBlacklist;
    private final TransactionRunner transactions;

    public AuthService(UserRepository userRepository, PasswordHasher passwordHasher, TokenProvider tokenProvider) {
        this(userRepository, passwordHasher, tokenProvider,
                new LoginAttemptLimiter(5, Duration.ofMinutes(15), Clock.systemUTC()),
                StoreMetricsRecorder.NOOP, TokenBlacklistStore.NOOP, DIRECT_TRANSACTION);
    }

    public AuthService(UserRepository userRepository, PasswordHasher passwordHasher, TokenProvider tokenProvider,
                       LoginAttemptLimiter loginAttempts) {
        this(userRepository, passwordHasher, tokenProvider, loginAttempts,
                StoreMetricsRecorder.NOOP, TokenBlacklistStore.NOOP, DIRECT_TRANSACTION);
    }

    public AuthService(UserRepository userRepository, PasswordHasher passwordHasher, TokenProvider tokenProvider,
                       LoginAttemptLimiter loginAttempts, StoreMetricsRecorder metrics) {
        this(userRepository, passwordHasher, tokenProvider, loginAttempts,
                metrics, TokenBlacklistStore.NOOP, DIRECT_TRANSACTION);
    }

    public AuthService(UserRepository userRepository, PasswordHasher passwordHasher, TokenProvider tokenProvider,
                       LoginAttemptLimiter loginAttempts, StoreMetricsRecorder metrics,
                       TokenBlacklistStore tokenBlacklist, TransactionRunner transactions) {
        this.userRepository = userRepository;
        this.passwordHasher = passwordHasher;
        this.tokenProvider = tokenProvider;
        this.loginAttempts = loginAttempts;
        this.metrics = metrics == null ? StoreMetricsRecorder.NOOP : metrics;
        this.tokenBlacklist = tokenBlacklist == null ? TokenBlacklistStore.NOOP : tokenBlacklist;
        this.transactions = transactions == null ? DIRECT_TRANSACTION : transactions;
    }

    public AuthResult register(String fullName, String email, String rawPassword) {
        PasswordPolicy.requireStrong(rawPassword);
        String normalizedEmail = normalizeEmail(email);
        if (userRepository.existsByEmail(normalizedEmail)) {
            throw new BusinessConflictException("Email đã được sử dụng");
        }

        User user = userRepository.save(new User(
                null,
                normalizedEmail,
                passwordHasher.hash(rawPassword),
                fullName.trim(),
                Role.CUSTOMER,
                UserStatus.ACTIVE,
                null
        ));
        metrics.recordAuthRegistration();
        return issue(user);
    }

    public AuthResult login(String email, String rawPassword) {
        String normalizedEmail = normalizeEmail(email);
        // Chặn trước khi kiểm tra mật khẩu, áp dụng cả email không tồn tại để không lộ tài khoản.
        try {
            loginAttempts.checkAllowed(normalizedEmail);
        } catch (TooManyAttemptsException throttled) {
            metrics.recordAuthLogin("throttled");
            throw throttled;
        }
        User user = userRepository.findByEmail(normalizedEmail)
                .filter(found -> found.status() == UserStatus.ACTIVE)
                .filter(found -> passwordHasher.matches(rawPassword, found.passwordHash()))
                .orElse(null);
        if (user == null) {
            loginAttempts.recordFailure(normalizedEmail);
            metrics.recordAuthLogin("invalid_credentials");
            throw new InvalidCredentialsException("Email hoặc mật khẩu không chính xác");
        }
        loginAttempts.recordSuccess(normalizedEmail);
        metrics.recordAuthLogin("success");
        return issue(user);
    }

    /**
     * Revokes only the given access token by adding its {@code jti} to the blacklist until expiration.
     * Other active sessions of the same account remain usable.
     */
    public void logout(String accessToken) {
        blacklistTokenIfValid(accessToken);
    }

    /**
     * Revokes every JWT issued so far for the account by incrementing {@code token_version} and also
     * blacklists the current token for immediate defense-in-depth.
     */
    public void revokeAllSessions(String email, String currentAccessToken) {
        String normalizedEmail = normalizeEmail(email);
        transactions.execute(() -> {
            var identity = userRepository.findIdentityByEmail(normalizedEmail)
                    .filter(account -> account.status() == UserStatus.ACTIVE)
                    .orElseThrow(() -> new InvalidCredentialsException("Tài khoản không còn hoạt động"));
            userRepository.revokeAllTokens(identity.id());
            return null;
        });
        blacklistTokenIfValid(currentAccessToken);
    }

    private void blacklistTokenIfValid(String accessToken) {
        if (accessToken == null || accessToken.isBlank()) {
            return;
        }
        tokenProvider.parseToken(accessToken.trim())
                .ifPresent(parsed -> tokenBlacklist.blacklist(parsed.tokenId(), parsed.expiresAt()));
    }

    private AuthResult issue(User user) {
        return new AuthResult(tokenProvider.generate(user.email(), user.role(), user.tokenVersion()),
                user.email(), user.role());
    }

    private String normalizeEmail(String email) {
        return email.trim().toLowerCase(Locale.ROOT);
    }

    public record AuthResult(String accessToken, String email, Role role) {
    }
}
