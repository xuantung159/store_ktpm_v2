package vn.edu.sales.api.system.user;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import vn.edu.sales.application.services.UserAdminService;
import vn.edu.sales.domain.model.Role;
import vn.edu.sales.domain.model.User;
import vn.edu.sales.domain.model.UserStatus;

@RestController
@RequestMapping("/api/admin/users")
public class AdminUserController {
    private final UserAdminService service;

    public AdminUserController(UserAdminService service) {
        this.service = service;
    }

    @PatchMapping("/{id}/status")
    @PreAuthorize("hasAuthority('USER_STATUS_WRITE')")
    public AdminUserResponse changeStatus(Authentication authentication, @PathVariable Long id,
                                          @Valid @RequestBody UpdateUserStatusRequest request) {
        return AdminUserResponse.from(service.changeStatus(authentication.getName(), id, request.status()));
    }

    @PatchMapping("/{id}/role")
    @PreAuthorize("hasAuthority('USER_ROLE_WRITE')")
    public AdminUserResponse changeRole(Authentication authentication, @PathVariable Long id,
                                        @Valid @RequestBody UpdateUserRoleRequest request) {
        return AdminUserResponse.from(service.changeRole(authentication.getName(), id, request.role()));
    }

    @PostMapping("/{id}/revoke-tokens")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasAuthority('USER_TOKEN_REVOKE')")
    public void revokeTokens(Authentication authentication, @PathVariable Long id) {
        service.revokeUserTokens(authentication.getName(), id);
    }

    public record UpdateUserStatusRequest(@NotNull UserStatus status) {
    }

    public record UpdateUserRoleRequest(@NotNull Role role) {
    }

    /** Deliberately has no password hash. */
    public record AdminUserResponse(Long id, String email, String fullName, Role role, UserStatus status) {
        static AdminUserResponse from(User user) {
            return new AdminUserResponse(user.id(), user.email(), user.fullName(), user.role(), user.status());
        }
    }
}