package vn.edu.sales.api.system.user;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import vn.edu.sales.application.services.PasswordChangeService;

@RestController
@RequestMapping("/api/users/me/password")
public class PasswordController {
    private final PasswordChangeService service;
    public PasswordController(PasswordChangeService service) { this.service = service; }

    @PostMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasAuthority('ACCOUNT_CHANGE_PASSWORD')")
    public void change(Authentication authentication,
                       @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
                       @Valid @RequestBody PasswordRequest request) {
        String token = authorization != null && authorization.startsWith("Bearer ")
                ? authorization.substring(7).trim()
                : null;
        service.change(authentication.getName(), request.currentPassword(), request.newPassword(), token);
    }

    public record PasswordRequest(@NotBlank String currentPassword,
                                  @NotBlank @Size(min = 12, max = 72) String newPassword) {}
}
