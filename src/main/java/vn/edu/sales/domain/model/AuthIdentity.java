package vn.edu.sales.domain.model;

import java.util.Set;

/**
 * What the security layer needs to know about an account: no password hash and no personal data,
 * so it is safe to keep in a shared cache.
 */
public record AuthIdentity(Long id, String email, Role role, UserStatus status, int tokenVersion) {
    public AuthIdentity {
        if (id == null) throw new IllegalArgumentException("Id người dùng không hợp lệ.");
        if (email == null || email.isBlank()) throw new IllegalArgumentException("Email không được để trống.");
        if (role == null) throw new IllegalArgumentException("Vai trò không hợp lệ.");
        if (status == null) throw new IllegalArgumentException("Trạng thái tài khoản không hợp lệ.");
        if (tokenVersion < 0) throw new IllegalArgumentException("Phiên bản token không hợp lệ.");
    }

    public Set<Permission> permissions() {
        return RolePermissions.of(role);
    }

    public boolean hasPermission(Permission permission) {
        return RolePermissions.hasPermission(role, permission);
    }

    public static AuthIdentity from(User user) {
        return new AuthIdentity(user.id(), user.email(), user.role(), user.status(), user.tokenVersion());
    }
}